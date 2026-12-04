#include <jni.h>

#include <algorithm>
#include <atomic>
#include <chrono>
#include <cmath>
#include <cstdint>
#include <cstdlib>
#include <cstdio>
#include <cstring>
#include <deque>
#include <exception>
#include <limits>
#include <memory>
#include <mutex>
#include <optional>
#include <string>
#include <string_view>
#include <unordered_map>
#include <unordered_set>
#include <vector>

#include "Luau/BuiltinDefinitions.h"
#include "Luau/Ast.h"
#include "Luau/Bytecode.h"
#include "Luau/Config.h"
#include "Luau/ConfigResolver.h"
#include "Luau/Error.h"
#include "Luau/FileResolver.h"
#include "Luau/Frontend.h"
#include "Luau/Parser.h"
#include "Luau/TypeArena.h"
#include "lua.h"
#include "lualib.h"
#include "luacode.h"

namespace leawind::luau
{
namespace
{
// The host callback surface has no panic hook because this build reports unprotected errors by
// throwing lua_exception. With LUA_USE_LONGJMP the VM would instead longjmp and call the panic hook,
// which nothing here installs, so a configuration drift has to be a build error.
static_assert(LUA_USE_LONGJMP == 0, "The host callback surface assumes Luau throws C++ exceptions instead of longjmp");

constexpr int VALUE_NIL = 0;
constexpr int VALUE_BOOLEAN = 1;
constexpr int VALUE_NUMBER = 2;
constexpr int VALUE_STRING = 3;
constexpr int VALUE_BUFFER = 4;
constexpr int VALUE_TABLE = 6;
constexpr int VALUE_VECTOR = 7;
constexpr int VALUE_HOST_FUNCTION = 8;
constexpr int VALUE_FUNCTION_REFERENCE = 9;
constexpr int VALUE_TABLE_REFERENCE = 10;
constexpr int VALUE_BUFFER_REFERENCE = 11;

constexpr size_t VALUE_VECTOR_BYTES = 3 * sizeof(LUA_VECTOR_TYPE);

static_assert(LUA_VECTOR_SIZE == 3 && LUA_VECTOR_DOUBLE == 0, "The JNI value codec assumes three single-precision vector components");

constexpr size_t VALUE_MAX_DEPTH = 32;
constexpr size_t VALUE_MAX_NODES = 10'000;
constexpr size_t VALUE_MAX_STRING_BYTES = 512 * 1024;
constexpr size_t VALUE_MAX_BUFFER_BYTES = 1024 * 1024;
constexpr size_t VALUE_MAX_TOTAL_BYTES = 1024 * 1024;
constexpr size_t ERROR_MAX_BYTES = 64 * 1024;

constexpr int EXECUTION_COMPLETED = 0;
constexpr int EXECUTION_RUNTIME_FAILED = 1;
constexpr int EXECUTION_RUNTIME_LIMIT = 2;
constexpr int EXECUTION_INTERRUPT_LIMIT = 3;
constexpr int EXECUTION_MEMORY_LIMIT = 4;
constexpr int EXECUTION_VALUE_ERROR = 5;
constexpr int EXECUTION_VALUE_LIMIT = 6;
constexpr int EXECUTION_HOST_CALL_LIMIT = 7;
constexpr int EXECUTION_HOST_OUTPUT_LIMIT = 8;
constexpr int EXECUTION_PAUSED = 9;
constexpr int EXECUTION_TERMINATED = 10;
constexpr int EXECUTION_YIELDED = 11;

enum class ActiveOperation
{
    None,
    Execute,
    Initialize,
    InvokeExport,
    Call,
};

enum class StepMode
{
    None,
    Into,
    Over,
    Out,
};

struct DebugStackFrame
{
    std::string moduleName;
    std::string functionName;
    int line = 0;
};

constexpr int PAUSE_REASON_BREAKPOINT = 0;
constexpr int PAUSE_REASON_REQUESTED = 1;
constexpr int PAUSE_REASON_STEP = 2;
constexpr int PAUSE_REASON_HOST_INTERRUPT = 3;

struct PauseSnapshot
{
    int reason = PAUSE_REASON_BREAKPOINT;
    std::string moduleName;
    int line = 0;
    size_t stackDepth = 0;
    std::vector<DebugStackFrame> stackFrames;
};

constexpr int DEBUG_VALUE_DATA = 0;
constexpr int DEBUG_VALUE_FUNCTION = 1;
constexpr int DEBUG_VALUE_THREAD = 2;
constexpr int DEBUG_VALUE_OPAQUE = 3;

/**
 * The debugger's view of the VM: the coroutines it created and the closures a pause retains.
 *
 * <p>It is declared before the VM state so that the thread-destruction callback still finds it
 * intact while the VM is being closed.
 */
struct DebugState
{
    std::unordered_map<lua_State*, jlong> threadIds;
    std::unordered_map<jlong, lua_State*> threads;
    jlong nextThreadId = 1;
    // The state lua_newstate created. It is not a coroutine, so it carries an identity the hooks can
    // report but it is left out of the coroutine list.
    lua_State* mainState = nullptr;
    std::unordered_map<const void*, jlong> functionHandles;
    std::unordered_map<jlong, int> functionRefs;
    jlong nextFunctionHandle = 1;
    std::unordered_set<lua_State*> singleStepThreads;

    jlong threadId(lua_State* thread)
    {
        const auto existing = threadIds.find(thread);
        if (existing != threadIds.end())
            return existing->second;
        const jlong id = nextThreadId++;
        threadIds.emplace(thread, id);
        threads.emplace(id, thread);
        return id;
    }

    /** The identity the thread already carries, or 0 when the VM never assigned one. */
    jlong findThreadId(lua_State* thread) const
    {
        const auto existing = threadIds.find(thread);
        return existing == threadIds.end() ? 0 : existing->second;
    }

    void forgetThread(lua_State* thread)
    {
        const auto existing = threadIds.find(thread);
        if (existing == threadIds.end())
            return;
        threads.erase(existing->second);
        threadIds.erase(existing);
        singleStepThreads.erase(thread);
    }
};

struct ExecutionContext
{
    size_t currentMemory = 0;
    size_t peakMemory = 0;
    size_t maxMemory = 0;
    uint64_t interruptChecks = 0;
    uint64_t maxInterruptChecks = 0;
    uint64_t hostCalls = 0;
    uint64_t maxHostCalls = 0;
    uint64_t hostOutputBytes = 0;
    uint64_t maxHostOutputBytes = 0;
    std::atomic<bool> pauseRequested = false;
    std::atomic<bool> terminateRequested = false;
    uint64_t elapsedNanos = 0;
    uint64_t maxRuntimeNanos = 0;
    std::chrono::steady_clock::time_point startedAt;
    std::chrono::steady_clock::time_point deadline;
    int exceededLimit = EXECUTION_COMPLETED;
    int lastStatus = EXECUTION_COMPLETED;
    // A host interrupt whose safepoint could not be broken at. Luau refuses lua_break across a
    // C-call boundary, so the break is deferred to the next safepoint instead of becoming an error.
    bool hostInterruptPending = false;
};

bool pauseForDebugger(lua_State* state, int reason);
bool hostInterrupt(lua_State* state, int gcState);
void hostUserThread(lua_State* parent, lua_State* child);
void hostDebugBreak(lua_State* state, int currentLine);
void hostDebugStep(lua_State* state, int currentLine);
void hostDebugInterrupt(lua_State* state, lua_State* suspended);
void hostDebugProtectedError(lua_State* state);
void hostBeforeResume(lua_State* state);
void hostAfterResume(lua_State* state);
void hostAllocate(lua_State* state, void* block, size_t oldSize, size_t newSize, uint8_t memCat, int tt, int tag);
void hostFree(lua_State* state, void* block);
int16_t hostAtom(lua_State* state, const char* data, size_t length);
void hostFinalizer(lua_State* state, lua_State* co);

void* limitedAllocate(void* userdata, void* pointer, size_t oldSize, size_t newSize)
{
    auto* context = static_cast<ExecutionContext*>(userdata);
    if (newSize == 0)
    {
        context->currentMemory = oldSize <= context->currentMemory ? context->currentMemory - oldSize : 0;
        std::free(pointer);
        return nullptr;
    }

    const size_t memoryWithoutOld = oldSize <= context->currentMemory ? context->currentMemory - oldSize : 0;
    if (newSize > context->maxMemory - std::min(memoryWithoutOld, context->maxMemory))
    {
        context->exceededLimit = EXECUTION_MEMORY_LIMIT;
        return nullptr;
    }

    void* result = std::realloc(pointer, newSize);
    if (result != nullptr)
    {
        context->currentMemory = memoryWithoutOld + newSize;
        context->peakMemory = std::max(context->peakMemory, context->currentMemory);
    }
    return result;
}

void executionInterrupt(lua_State* state, int gcState);


struct LuaStateCloser
{
    void operator()(lua_State* state) const
    {
        if (state != nullptr)
            lua_close(state);
    }
};

using LuaStatePtr = std::unique_ptr<lua_State, LuaStateCloser>;
using BytecodePtr = std::unique_ptr<char, decltype(&std::free)>;

struct NativeScriptInstance;
struct ValueCodecContext;
int requireSourceModule(lua_State* state);
int continueSourceModule(lua_State* state, int status);
void inheritScriptThread(lua_State* parent, lua_State* child);
void debuggerBreak(lua_State* state, lua_Debug* debug);
void debuggerStep(lua_State* state, lua_Debug* debug);
void stepDebugger(lua_State* state, NativeScriptInstance& instance);
void debuggerInterrupt(lua_State* state, lua_Debug* debug);
bool pushHostModule(lua_State* state, NativeScriptInstance* instance, std::string_view moduleName);
bool applyLibraryExtensions(
    NativeScriptInstance& instance,
    JNIEnv* env,
    jobjectArray libraryNamesUtf8,
    jobjectArray memberNamesUtf8,
    jobjectArray values
);
bool pushHostFunction(lua_State* state, NativeScriptInstance* instance, JNIEnv* env, jobject function);
int invokeHostFunction(lua_State* state);
void reportAndClearJavaException(JNIEnv* env);

// GcOperation mirrors lua_GCOp in declaration order, so the Java constants and the upstream enum
// have to stay in step.
static_assert(
    LUA_GCSTOP == 0 && LUA_GCRESTART == 1 && LUA_GCCOLLECT == 2 && LUA_GCCOUNT == 3 && LUA_GCCOUNTB == 4 && LUA_GCISRUNNING == 5 && LUA_GCSTEP == 6 &&
        LUA_GCSETGOAL == 7 && LUA_GCSETSTEPMUL == 8 && LUA_GCSETSTEPSIZE == 9 && LUA_GCISPAUSED == 10,
    "GcOperation in Java mirrors the lua_GCOp order"
);

struct BuiltinLibrary
{
    uint32_t bit;
    const char* name;
    lua_CFunction open;
};

// Mirrors lualibs[] in VM/src/linit.cpp: the same openers in the same order and with the same call
// protocol, so opening a subset has exactly the effect luaL_openlibs has for the selected entries.
// The class library luaL_openlibs opens behind a debug flag is not part of the default set, so it is
// not part of this table either.
const BuiltinLibrary BUILTIN_LIBRARIES[] = {
    {1u << 0, "", luaopen_base},
    {1u << 1, LUA_COLIBNAME, luaopen_coroutine},
    {1u << 2, LUA_TABLIBNAME, luaopen_table},
    {1u << 3, LUA_OSLIBNAME, luaopen_os},
    {1u << 4, LUA_STRLIBNAME, luaopen_string},
    {1u << 5, LUA_MATHLIBNAME, luaopen_math},
    {1u << 6, LUA_DBLIBNAME, luaopen_debug},
    {1u << 7, LUA_UTF8LIBNAME, luaopen_utf8},
    {1u << 8, LUA_BITLIBNAME, luaopen_bit32},
    {1u << 9, LUA_BUFFERLIBNAME, luaopen_buffer},
    {1u << 10, LUA_VECLIBNAME, luaopen_vector},
};

constexpr uint32_t ALL_BUILTIN_LIBRARIES = (1u << 11) - 1;

static_assert(sizeof(BUILTIN_LIBRARIES) / sizeof(BUILTIN_LIBRARIES[0]) == 11, "StandardLibrary in Java mirrors this table, one bit per entry");

void openSelectedLibraries(lua_State* state, uint32_t mask)
{
    for (const BuiltinLibrary& library : BUILTIN_LIBRARIES)
    {
        if ((mask & library.bit) == 0)
            continue;

        lua_pushcfunction(state, library.open, nullptr);
        lua_pushstring(state, library.name);
        lua_call(state, 1, 0);
    }
}

/**
 * Removes the global every unselected library would open from a type environment, so an analysis
 * sees exactly the globals a VM configured with the same selection has. Upstream registers every
 * builtin at once and has no per-library switch, so this is a name-based removal of the one global
 * each library opens.
 */
void closeUnselectedLibraries(Luau::GlobalTypes& globals, uint32_t mask)
{
    for (const BuiltinLibrary& library : BUILTIN_LIBRARIES)
    {
        if (library.name == nullptr || library.name[0] == '\0' || (mask & library.bit) != 0)
            continue;

        Luau::AstName name = globals.globalNames.names->get(library.name);
        if (name.value != nullptr)
            globals.globalScope->bindings.erase(name);
    }
}

struct MetatableEntry
{
    jobject table = nullptr;
    int reference = LUA_REFNIL;
};

/** The Java function a host closure calls. The closure carries the handle as its only upvalue. */
struct HostFunctionHandle
{
    jobject function = nullptr;
};

struct NativeScriptInstance
{
    ExecutionContext context;
    DebugState debugState;
    LuaStatePtr globalState;
    lua_State* thread = nullptr;
    std::string rootModuleName;
    std::unordered_map<std::string, std::string> moduleBytecodes;
    std::unordered_map<std::string, int> moduleCache;
    // The root closure of every loaded module, retained in the registry so module breakpoints and
    // coverage can reach the same prototype the VM executed.
    std::unordered_map<std::string, int> moduleClosureRefs;
    std::unordered_set<std::string> loadingModules;
    std::unordered_map<std::string, std::unordered_set<int>> breakpoints;
    // The tables the host handed to this VM, so the runtime recognizes them by where they came from
    // instead of by their readonly flag. Weak keys keep the record for saved host tables without
    // retaining collected ones.
    int hostTableMarkRef = -1;
    JavaVM* javaVm = nullptr;
    jobject hostRegistry = nullptr;
    jobject hostCallbacks = nullptr;
    jobject currentHostContext = nullptr;
    // Set only when the VM itself cannot be used any more, which takes a failed boundary crossing
    // rather than a Luau outcome: a script error, a reached limit or a debugger termination leaves
    // the VM fully usable.
    bool faulted = false;
    bool sandboxed = true;
    bool hostTablesReadonly = true;
    bool initialized = false;
    bool paused = false;
    bool skipBreakpointOnce = false;
    ActiveOperation activeOperation = ActiveOperation::None;
    StepMode stepMode = StepMode::None;
    std::string stepStartModule;
    int stepStartLine = 0;
    size_t stepStartDepth = 0;
    lua_State* stepActiveThread = nullptr;
    size_t stepDormantDepth = 0;
    std::optional<PauseSnapshot> pauseSnapshot;
    std::vector<lua_State*> pausedThreads;
    int exportsRef = -1;
    // The return values of the most recent root execution, retained so the host can adopt one of
    // them as the export table after the run. The next root execution releases them.
    int lastResultRef = -1;
    int lastResultCount = 0;
    // Every handle the host holds occupies one registry slot, which is what keeps the value it names
    // reachable. A slot outlives the call that produced it and dies with the VM.
    std::unordered_map<int64_t, int> references;
    int64_t nextReferenceId = 1;
    // The state whose thread runs the host call in progress; null outside a host call.
    lua_State* activeCallState = nullptr;
    // A one-shot execution closes its VM when the call returns, so a reference it handed out could
    // never be used; such an execution reports one as an unrepresentable value instead.
    bool allowReferences = true;
    std::unordered_map<jint, MetatableEntry> metatableRefs;
    std::vector<std::unique_ptr<HostFunctionHandle>> hostFunctions;
    std::string creationError;

    NativeScriptInstance(
        JNIEnv* env,
        std::string rootModuleName,
        std::unordered_map<std::string, std::string> moduleBytecodes,
        jobject hostRegistry,
        jobjectArray globalNamesUtf8,
        jobjectArray globalValues,
        size_t maxMemory,
        jobject hostCallbacks,
        uint32_t libraryMask,
        bool sandboxed,
        bool hostTablesReadonly,
        bool requireGlobal,
        jobject requireLoader,
        jobjectArray extensionLibraryNamesUtf8,
        jobjectArray extensionKeysUtf8,
        jobjectArray extensionValues
    )
        : globalState(nullptr)
        , rootModuleName(std::move(rootModuleName))
        , moduleBytecodes(std::move(moduleBytecodes))
        , sandboxed(sandboxed)
        , hostTablesReadonly(hostTablesReadonly)
    {
        if (env->GetJavaVM(&javaVm) != JNI_OK)
            return;
        this->hostRegistry = env->NewGlobalRef(hostRegistry);
        if (this->hostRegistry == nullptr)
            return;
        if (hostCallbacks != nullptr)
        {
            this->hostCallbacks = env->NewGlobalRef(hostCallbacks);
            if (this->hostCallbacks == nullptr)
                return;
        }

        context.maxMemory = maxMemory;
        globalState.reset(lua_newstate(limitedAllocate, &context));
        if (globalState == nullptr)
            return;
        debugState.mainState = globalState.get();


        createHostTableMark(globalState.get());
        hostTableMarkRef = lua_ref(globalState.get(), -1);
        lua_pop(globalState.get(), 1);

        openSelectedLibraries(globalState.get(), libraryMask);
        // The instance is reachable from the state before anything is pushed into it, so a value
        // that needs the VM (a table, a host function) can be pushed by the same code the rest of
        // the boundary uses.
        lua_setthreaddata(globalState.get(), this);
        if (!applyLibraryExtensions(*this, env, extensionLibraryNamesUtf8, extensionKeysUtf8, extensionValues))
            return;
        if (requireGlobal)
        {
            if (requireLoader != nullptr)
            {
                if (!pushHostFunction(globalState.get(), this, env, requireLoader))
                {
                    if (!env->ExceptionCheck())
                        creationError = "Host module loader could not be pushed";
                    return;
                }
            }
            else
                lua_pushcclosurek(globalState.get(), requireSourceModule, "require", 0, continueSourceModule);
            lua_setglobal(globalState.get(), "require");
        }

        // Host globals are pushed before the sandbox freezes the global table, so a script reads them
        // from a table it cannot modify; writing the same name only shadows it in its own thread.
        if (!pushGlobals(env, globalNamesUtf8, globalValues))
            return;

        if (sandboxed)
        {
            luaL_sandbox(globalState.get());
            // The sandbox freezes every table the global table holds, host globals included, which
            // is what a host that asked for mutable host tables has to be released from.
            if (!hostTablesReadonly)
                releaseHostTablesReadonly();
        }
        // The host owns lua_Callbacks::userdata, the one slot Luau promises never to overwrite, so
        // the runtime state lives in the thread data lua_getthreaddata returns instead.
        lua_Callbacks* callbacks = lua_callbacks(globalState.get());
        callbacks->userthread = inheritScriptThread;
        callbacks->debugbreak = debuggerBreak;
        callbacks->debugstep = debuggerStep;
        callbacks->debuginterrupt = debuggerInterrupt;
        if (this->hostCallbacks != nullptr)
        {
            callbacks->debugprotectederror = hostDebugProtectedError;
            callbacks->preresume = hostBeforeResume;
            callbacks->postresume = hostAfterResume;
            callbacks->onallocate = hostAllocate;
            callbacks->onfree = hostFree;
            callbacks->useratom = hostAtom;
            callbacks->userfinalizer = hostFinalizer;
        }

        thread = lua_newthread(globalState.get());
        if (thread != nullptr)
        {
            if (sandboxed)
                luaL_sandboxthread(thread);
            lua_setthreaddata(thread, this);
        }
    }

    bool pushGlobals(JNIEnv* env, jobjectArray globalNamesUtf8, jobjectArray globalValues);

    /** Pushes the weak-keyed table that records the tables the host pushed into this VM. */
    void createHostTableMark(lua_State* state)
    {
        lua_newtable(state);
        lua_newtable(state);
        lua_pushliteral(state, "__mode");
        lua_pushliteral(state, "k");
        lua_rawset(state, -3);
        lua_setmetatable(state, -2);
    }

    /**
     * Clears the readonly flag of every table the host pushed before the sandbox froze the global
     * table. The tables are referenced first so that a collection during the traversal cannot change
     * the set being walked.
     */
    void releaseHostTablesReadonly()
    {
        if (hostTableMarkRef == LUA_REFNIL)
            return;
        std::vector<int> tableReferences;
        lua_getref(globalState.get(), hostTableMarkRef);
        const int markIndex = lua_absindex(globalState.get(), -1);
        lua_pushnil(globalState.get());
        while (lua_next(globalState.get(), markIndex) != 0)
        {
            // lua_ref leaves its value in place, so the key copy and the value both come off before
            // the next step expects the key at the top.
            lua_pushvalue(globalState.get(), -2);
            tableReferences.push_back(lua_ref(globalState.get(), -1));
            lua_pop(globalState.get(), 2);
        }
        lua_pop(globalState.get(), 1);
        for (int reference : tableReferences)
        {
            lua_getref(globalState.get(), reference);
            lua_setreadonly(globalState.get(), -1, false);
            lua_pop(globalState.get(), 1);
            lua_unref(globalState.get(), reference);
        }
    }

    void rememberHostTable(lua_State* owner, int index)
    {
        if (hostTableMarkRef == LUA_REFNIL)
            return;
        const int absoluteIndex = lua_absindex(owner, index);
        lua_getref(owner, hostTableMarkRef);
        lua_pushvalue(owner, absoluteIndex);
        lua_pushboolean(owner, 1);
        lua_rawset(owner, -3);
        lua_pop(owner, 1);
    }

    bool isHostTable(lua_State* owner, int index) const
    {
        if (hostTableMarkRef == LUA_REFNIL)
            return false;
        const int absoluteIndex = lua_absindex(owner, index);
        lua_getref(owner, hostTableMarkRef);
        lua_pushvalue(owner, absoluteIndex);
        lua_rawget(owner, -2);
        const bool marked = lua_toboolean(owner, -1) != 0;
        lua_pop(owner, 2);
        return marked;
    }

    /** Retains the value at {@code index} and returns the handle id the host sees. */
    int64_t retainReference(lua_State* owner, int index)
    {
        lua_pushvalue(owner, index);
        const int slot = lua_ref(owner, -1);
        lua_pop(owner, 1);
        if (slot <= 0)
            return 0;
        const int64_t id = nextReferenceId++;
        references.emplace(id, slot);
        return id;
    }

    /** Pushes the value a handle names; false when the handle is not one of this VM's. */
    bool pushReference(lua_State* owner, int64_t id)
    {
        const auto entry = references.find(id);
        if (entry == references.end())
            return false;
        lua_getref(owner, entry->second);
        return true;
    }

    bool releaseReference(int64_t id)
    {
        const auto entry = references.find(id);
        if (entry == references.end())
            return false;
        if (globalState != nullptr)
            lua_unref(globalState.get(), entry->second);
        references.erase(entry);
        return true;
    }

    void releaseReferences()
    {
        if (globalState != nullptr)
        {
            for (const auto& entry : references)
                lua_unref(globalState.get(), entry.second);
        }
        references.clear();
    }


    ~NativeScriptInstance()
    {
        releaseDebugFunctions();
        if (globalState != nullptr)
        {
            for (const auto& entry : moduleClosureRefs)
                lua_unref(globalState.get(), entry.second);
        }
        moduleClosureRefs.clear();
        releaseReferences();
        // Closing the VM frees its threads and heap blocks, which is where the host's thread and
        // free hooks fire, so the references those hooks use have to outlive the close.
        globalState.reset();
        if (javaVm == nullptr)
            return;
        JNIEnv* env = nullptr;
        if (javaVm->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_1_8) != JNI_OK)
            return;
        for (auto& entry : metatableRefs)
        {
            if (entry.second.table != nullptr)
                env->DeleteGlobalRef(entry.second.table);
        }
        for (auto& handle : hostFunctions)
        {
            if (handle->function != nullptr)
                env->DeleteGlobalRef(handle->function);
        }
        if (hostRegistry != nullptr)
            env->DeleteGlobalRef(hostRegistry);
        if (hostCallbacks != nullptr)
            env->DeleteGlobalRef(hostCallbacks);
    }

    bool valid() const
    {
        return creationError.empty() && hostRegistry != nullptr && globalState != nullptr && thread != nullptr &&
               moduleBytecodes.find(rootModuleName) != moduleBytecodes.end();
    }

    /** Releases the closures a pause retained; called when the pause ends or the VM is closed. */
    void releaseDebugFunctions()
    {
        if (thread != nullptr && globalState != nullptr)
        {
            for (const auto& entry : debugState.functionRefs)
                lua_unref(thread, entry.second);
        }
        debugState.functionHandles.clear();
        debugState.functionRefs.clear();
    }

    /** Releases the return values of the most recent root execution. */
    void clearLastResult()
    {
        if (lastResultRef != -1 && globalState != nullptr)
            lua_unref(globalState.get(), lastResultRef);
        lastResultRef = -1;
        lastResultCount = 0;
    }

    /** Retains the values on the thread stack so a later bindExports can adopt one of them. */
    void retainLastResult(lua_State* stack)
    {
        clearLastResult();
        const int count = lua_gettop(stack);
        if (count <= 0)
            return;
        lua_createtable(stack, count, 0);
        for (int index = 1; index <= count; ++index)
        {
            lua_pushvalue(stack, index);
            lua_rawseti(stack, -2, index);
        }
        lastResultRef = lua_ref(stack, -1);
        lastResultCount = count;
        lua_pop(stack, 1);
    }

    /** Adopts the table at the given stack index as the export table invokeExport reads names from. */
    void adoptExports(lua_State* stack, int index)
    {
        if (exportsRef != -1 && globalState != nullptr)
            lua_unref(globalState.get(), exportsRef);
        lua_pushvalue(stack, index);
        exportsRef = lua_ref(stack, -1);
        lua_pop(stack, 1);
        initialized = true;
    }

    JNIEnv* environment() const
    {
        JNIEnv* env = nullptr;
        if (javaVm == nullptr || javaVm->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_1_8) != JNI_OK)
            return nullptr;
        return env;
    }
};

void executionInterrupt(lua_State* state, int gcState)
{
    auto* instance = static_cast<NativeScriptInstance*>(lua_getthreaddata(state));
    if (instance == nullptr)
        return;
    ExecutionContext& context = instance->context;
    // Upstream calls this hook at every safepoint, including the collector's. Counting at the entry
    // is therefore the one observable quantity: how many times the VM reached a safepoint.
    ++context.interruptChecks;

    const bool interrupted = context.hostInterruptPending || hostInterrupt(state, gcState);
    if (interrupted)
    {
        // A host interrupt ends the resume at a break, which upstream reports as LUA_BREAK. A break
        // is only legal outside a C-call boundary and only a script safepoint can name a source
        // position, so a safepoint that cannot break keeps the request for the next one.
        const bool canBreak = gcState < 0 && lua_isyieldable(state);
        context.hostInterruptPending = !canBreak || !pauseForDebugger(state, PAUSE_REASON_HOST_INTERRUPT);
        return;
    }

    if (gcState >= 0)
        return;

    // Once a hard limit is reached, keep the interrupt installed. A Lua error can be caught by
    // pcall/xpcall and execution would continue without any further safepoint checks; LUA_BREAK
    // exits the current resume and is classified by finishExecution using exceededLimit.
    if (context.exceededLimit != EXECUTION_COMPLETED)
    {
        lua_break(state);
        return;
    }

    if (context.interruptChecks > context.maxInterruptChecks)
        context.exceededLimit = EXECUTION_INTERRUPT_LIMIT;
    else if (std::chrono::steady_clock::now() >= context.deadline)
        context.exceededLimit = EXECUTION_RUNTIME_LIMIT;
    else if (context.terminateRequested.exchange(false))
        context.exceededLimit = EXECUTION_TERMINATED;
    else if (context.pauseRequested.exchange(false))
    {
        if (lua_isyieldable(state) && pauseForDebugger(state, PAUSE_REASON_REQUESTED))
            return;
        context.pauseRequested.store(true);
        return;
    }
    else
        return;

    lua_break(state);
}

/**
 * Keeps the debugger's coroutine set and the host's thread view in step with the VM.
 *
 * <p>Luau reports thread creation and destruction through the userthread callback. A thread that is
 * created is recorded before the host hears about it, so the identity the host is told is the one
 * {@code DebugThread} carries; a thread that is collected is reported with the identity it kept and
 * is forgotten afterwards.
 */
void inheritScriptThread(lua_State* parent, lua_State* child)
{
    if (parent == nullptr)
    {
        hostUserThread(nullptr, child);
        if (auto* instance = static_cast<NativeScriptInstance*>(lua_getthreaddata(child)); instance != nullptr)
            instance->debugState.forgetThread(child);
        return;
    }

    lua_setthreaddata(child, lua_getthreaddata(parent));
    auto* instance = static_cast<NativeScriptInstance*>(lua_getthreaddata(parent));
    if (instance != nullptr)
        instance->debugState.threadId(child);
    hostUserThread(parent, child);
}

class InMemorySourceResolver final : public Luau::FileResolver
{
public:
    explicit InMemorySourceResolver(std::unordered_map<std::string, std::string> sources)
        : sources(std::move(sources))
    {
    }

    std::optional<Luau::SourceCode> readSource(const Luau::ModuleName& requestedName) override
    {
        const auto source = sources.find(requestedName);
        if (source == sources.end())
            return std::nullopt;
        return Luau::SourceCode{source->second, Luau::SourceCode::Module};
    }

    std::optional<Luau::ModuleInfo> resolveModule(const Luau::ModuleInfo*, Luau::AstExpr* expression, const Luau::TypeCheckLimits&) override
    {
        if (const auto* name = expression->as<Luau::AstExprConstantString>())
            return Luau::ModuleInfo{std::string(name->value.data, name->value.size)};
        return std::nullopt;
    }

private:
    std::unordered_map<std::string, std::string> sources;
};

/** Hands the type checker the mode the embedding host chose for every module. */
class ModeConfigResolver final : public Luau::ConfigResolver
{
public:
    explicit ModeConfigResolver(Luau::Mode mode)
    {
        config.mode = mode;
    }

    const Luau::Config& getConfig(const Luau::ModuleName&, const Luau::TypeCheckLimits&) const override
    {
        return config;
    }

private:
    Luau::Config config;
};

/** JNI classes and members resolved once per process; global references live for its lifetime. */
struct JniSymbols
{
    jclass nativeValue = nullptr;
    jmethodID nativeValueConstructor = nullptr;
    jmethodID nativeValueFullConstructor = nullptr;
    jmethodID nativeValueKind = nullptr;
    jmethodID nativeValueReference = nullptr;
    jmethodID nativeValueIdentity = nullptr;
    jmethodID nativeValueBoolean = nullptr;
    jmethodID nativeValueNumber = nullptr;
    jmethodID nativeValueX = nullptr;
    jmethodID nativeValueY = nullptr;
    jmethodID nativeValueZ = nullptr;
    jmethodID nativeValueBytes = nullptr;
    jmethodID nativeValueElements = nullptr;
    jmethodID nativeValueKeys = nullptr;
    jmethodID nativeValueMetatable = nullptr;
    jmethodID nativeValueFunction = nullptr;

    jclass byteArray = nullptr;
    jclass string = nullptr;
    jmethodID stringConstructor = nullptr;

    jclass exception = nullptr;
    jmethodID exceptionConstructor = nullptr;

    jclass stackFrame = nullptr;
    jmethodID stackFrameConstructor = nullptr;

    jclass pauseInfo = nullptr;
    jmethodID pauseInfoConstructor = nullptr;

    jclass errorValue = nullptr;
    jmethodID errorValueConstructor = nullptr;

    jclass executionResult = nullptr;
    jmethodID executionResultConstructor = nullptr;

    jclass compilationDiagnostic = nullptr;
    jmethodID compilationDiagnosticConstructor = nullptr;

    jclass compilationResult = nullptr;
    jmethodID compilationResultConstructor = nullptr;

    jclass hostRegistry = nullptr;
    jmethodID hostRegistryExports = nullptr;
    jmethodID hostRegistryInvoke = nullptr;

    jclass hostCallResult = nullptr;
    jmethodID hostCallResultConstructor = nullptr;


    jclass hostFunction = nullptr;
    jmethodID hostFunctionKeepsTableReferences = nullptr;

    jclass compileConstant = nullptr;
    jmethodID compileConstantConstructor = nullptr;

    jclass libraryMemberTypeCallback = nullptr;
    jmethodID libraryMemberTypeApply = nullptr;

    jclass libraryMemberConstantCallback = nullptr;
    jmethodID libraryMemberConstantApply = nullptr;

    jclass map = nullptr;
    jmethodID mapSize = nullptr;
    jmethodID mapEntrySet = nullptr;

    jclass mapEntry = nullptr;
    jmethodID mapEntryKey = nullptr;
    jmethodID mapEntryValue = nullptr;

    jclass set = nullptr;
    jmethodID setIterator = nullptr;

    jclass iterator = nullptr;
    jmethodID iteratorHasNext = nullptr;
    jmethodID iteratorNext = nullptr;

    jclass optional = nullptr;
    jmethodID optionalIsPresent = nullptr;
    jmethodID optionalGet = nullptr;

    jclass system = nullptr;
    jmethodID systemIdentityHashCode = nullptr;

    jclass standardCharsets = nullptr;
    jobject utf8Charset = nullptr;
    jmethodID stringGetBytes = nullptr;

    jmethodID hostCallResultStatus = nullptr;
    jmethodID hostCallResultValues = nullptr;
    jmethodID hostCallResultMessage = nullptr;
    jmethodID hostCallResultOutput = nullptr;
    jmethodID hostCallResultErrorValue = nullptr;

    jclass debugThread = nullptr;
    jmethodID debugThreadConstructor = nullptr;
    jclass debugFunction = nullptr;
    jmethodID debugFunctionConstructor = nullptr;
    jmethodID debugFunctionHandle = nullptr;
    jclass debugValue = nullptr;
    jmethodID debugValueConstructor = nullptr;
    jmethodID debugValueKind = nullptr;
    jmethodID debugValueData = nullptr;
    jmethodID debugValueFunction = nullptr;
    jclass debugVariable = nullptr;
    jmethodID debugVariableConstructor = nullptr;
    jclass debugFrame = nullptr;
    jmethodID debugFrameConstructor = nullptr;

    jclass functionCoverage = nullptr;
    jmethodID functionCoverageConstructor = nullptr;

    jclass runnable = nullptr;
    jmethodID runnableRun = nullptr;
};

struct JniMethod
{
    const char* name;
    const char* signature;
    jmethodID* target;
};

template<size_t Count>
bool resolveMethods(JNIEnv* env, jclass owner, const JniMethod (&methods)[Count])
{
    for (const JniMethod& method : methods)
    {
        *method.target = env->GetMethodID(owner, method.name, method.signature);
        if (*method.target == nullptr)
            return false;
    }
    return true;
}

jclass resolveClass(JNIEnv* env, const char* name)
{
    jclass localClass = env->FindClass(name);
    if (localClass == nullptr)
        return nullptr;
    auto* globalClass = static_cast<jclass>(env->NewGlobalRef(localClass));
    env->DeleteLocalRef(localClass);
    return globalClass;
}

/** Releases the classes of a partially resolved symbol set; a pending JNI exception stays pending. */
void releaseJniSymbols(JNIEnv* env, JniSymbols& symbols)
{
    jclass* classes[] = {
        &symbols.nativeValue,
        &symbols.byteArray,
        &symbols.string,
        &symbols.exception,
        &symbols.stackFrame,
        &symbols.pauseInfo,
        &symbols.errorValue,
        &symbols.executionResult,
        &symbols.compilationDiagnostic,
        &symbols.hostRegistry,
        &symbols.hostCallResult,
        &symbols.hostFunction,
        &symbols.compileConstant,
        &symbols.libraryMemberTypeCallback,
        &symbols.libraryMemberConstantCallback,
        &symbols.map,
        &symbols.mapEntry,
        &symbols.set,
        &symbols.iterator,
        &symbols.optional,
        &symbols.system,
        &symbols.standardCharsets,
        &symbols.debugThread,
        &symbols.debugFunction,
        &symbols.debugValue,
        &symbols.debugVariable,
        &symbols.debugFrame,
        &symbols.functionCoverage,
        &symbols.runnable,
    };
    for (jclass* entry : classes)
    {
        if (*entry != nullptr)
        {
            env->DeleteGlobalRef(*entry);
            *entry = nullptr;
        }
    }
    if (symbols.utf8Charset != nullptr)
    {
        env->DeleteGlobalRef(symbols.utf8Charset);
        symbols.utf8Charset = nullptr;
    }
}

bool resolveJniSymbols(JNIEnv* env, JniSymbols& symbols)
{
    symbols.nativeValue = resolveClass(env, "io/github/leawind/luau/internal/jni/NativeValue");
    if (symbols.nativeValue == nullptr)
        return false;
    const JniMethod nativeValueMethods[] = {
        {
            "<init>",
            "(IZDFFFJI[B[Lio/github/leawind/luau/internal/jni/NativeValue;"
            "[Lio/github/leawind/luau/internal/jni/NativeValue;)V",
            &symbols.nativeValueConstructor,
        },
        {
            "<init>",
            "(IZDFFFJI[B[Lio/github/leawind/luau/internal/jni/NativeValue;"
            "[Lio/github/leawind/luau/internal/jni/NativeValue;"
            "Lio/github/leawind/luau/internal/jni/NativeValue;"
            "Lio/github/leawind/luau/v1/api/host/HostFunction;)V",
            &symbols.nativeValueFullConstructor,
        },
        {"kind", "()I", &symbols.nativeValueKind},
        {"reference", "()J", &symbols.nativeValueReference},
        {"booleanValue", "()Z", &symbols.nativeValueBoolean},
        {"numberValue", "()D", &symbols.nativeValueNumber},
        {"x", "()F", &symbols.nativeValueX},
        {"y", "()F", &symbols.nativeValueY},
        {"z", "()F", &symbols.nativeValueZ},
        {"bytes", "()[B", &symbols.nativeValueBytes},
        {
            "elements",
            "()[Lio/github/leawind/luau/internal/jni/NativeValue;",
            &symbols.nativeValueElements,
        },
        {
            "keys",
            "()[Lio/github/leawind/luau/internal/jni/NativeValue;",
            &symbols.nativeValueKeys,
        },
        {"identity", "()I", &symbols.nativeValueIdentity},
        {
            "metatable",
            "()Lio/github/leawind/luau/internal/jni/NativeValue;",
            &symbols.nativeValueMetatable,
        },
        {
            "function",
            "()Lio/github/leawind/luau/v1/api/host/HostFunction;",
            &symbols.nativeValueFunction,
        },
    };
    if (!resolveMethods(env, symbols.nativeValue, nativeValueMethods))
        return false;

    symbols.byteArray = resolveClass(env, "[B");
    if (symbols.byteArray == nullptr)
        return false;

    symbols.string = resolveClass(env, "java/lang/String");
    if (symbols.string == nullptr)
        return false;
    const JniMethod stringMethods[] = {
        {"<init>", "([BLjava/lang/String;)V", &symbols.stringConstructor},
        {"getBytes", "(Ljava/nio/charset/Charset;)[B", &symbols.stringGetBytes},
    };
    if (!resolveMethods(env, symbols.string, stringMethods))
        return false;

    symbols.exception = resolveClass(env, "io/github/leawind/luau/internal/jni/NativeLuauException");
    if (symbols.exception == nullptr)
        return false;
    const JniMethod exceptionMethods[] = {
        {"<init>", "(Ljava/lang/String;)V", &symbols.exceptionConstructor},
    };
    if (!resolveMethods(env, symbols.exception, exceptionMethods))
        return false;

    symbols.stackFrame = resolveClass(env, "io/github/leawind/luau/internal/jni/NativeStackFrame");
    if (symbols.stackFrame == nullptr)
        return false;
    const JniMethod stackFrameMethods[] = {
        {"<init>", "([B[BI)V", &symbols.stackFrameConstructor},
    };
    if (!resolveMethods(env, symbols.stackFrame, stackFrameMethods))
        return false;

    symbols.pauseInfo = resolveClass(env, "io/github/leawind/luau/internal/jni/NativePauseInfo");
    if (symbols.pauseInfo == nullptr)
        return false;
    const JniMethod pauseInfoMethods[] = {
        {
            "<init>",
            "(I[BII[Lio/github/leawind/luau/internal/jni/NativeStackFrame;)V",
            &symbols.pauseInfoConstructor,
        },
    };
    if (!resolveMethods(env, symbols.pauseInfo, pauseInfoMethods))
        return false;

    symbols.errorValue = resolveClass(env, "io/github/leawind/luau/internal/jni/NativeErrorValue");
    if (symbols.errorValue == nullptr)
        return false;
    const JniMethod errorValueMethods[] = {
        {
            "<init>",
            "(Lio/github/leawind/luau/internal/jni/NativeValue;[B)V",
            &symbols.errorValueConstructor,
        },
    };
    if (!resolveMethods(env, symbols.errorValue, errorValueMethods))
        return false;

    symbols.executionResult = resolveClass(env, "io/github/leawind/luau/internal/jni/NativeExecutionResult");
    if (symbols.executionResult == nullptr)
        return false;
    const JniMethod executionResultMethods[] = {
        {
            "<init>",
            "(I[Lio/github/leawind/luau/internal/jni/NativeValue;[BJJJJJJ"
            "Lio/github/leawind/luau/internal/jni/NativePauseInfo;"
            "Lio/github/leawind/luau/internal/jni/NativeErrorValue;)V",
            &symbols.executionResultConstructor,
        },
    };
    if (!resolveMethods(env, symbols.executionResult, executionResultMethods))
        return false;

    symbols.compilationDiagnostic = resolveClass(env, "io/github/leawind/luau/internal/jni/NativeCompilationDiagnostic");
    if (symbols.compilationDiagnostic == nullptr)
        return false;
    const JniMethod compilationDiagnosticMethods[] = {
        {"<init>", "(II[B[B[BIIII)V", &symbols.compilationDiagnosticConstructor},
    };
    if (!resolveMethods(env, symbols.compilationDiagnostic, compilationDiagnosticMethods))
        return false;

    symbols.compilationResult = resolveClass(env, "io/github/leawind/luau/internal/jni/NativeCompilationResult");
    if (symbols.compilationResult == nullptr)
        return false;
    const JniMethod compilationResultMethods[] = {
        {"<init>", "([B[B)V", &symbols.compilationResultConstructor},
    };
    if (!resolveMethods(env, symbols.compilationResult, compilationResultMethods))
        return false;

    symbols.hostRegistry = resolveClass(env, "io/github/leawind/luau/internal/jni/NativeHostRegistry");
    if (symbols.hostRegistry == nullptr)
        return false;
    const JniMethod hostRegistryMethods[] = {
        {
            "exports",
            "([B)Lio/github/leawind/luau/internal/jni/NativeValue;",
            &symbols.hostRegistryExports,
        },
        {
            "invoke",
            "(Lio/github/leawind/luau/v1/api/host/HostFunction;"
            "[Lio/github/leawind/luau/internal/jni/NativeValue;"
            "Lio/github/leawind/luau/v1/api/host/HostCallContext;)"
            "Lio/github/leawind/luau/internal/jni/NativeHostCallResult;",
            &symbols.hostRegistryInvoke,
        },
    };
    if (!resolveMethods(env, symbols.hostRegistry, hostRegistryMethods))
        return false;

    symbols.hostCallResult = resolveClass(env, "io/github/leawind/luau/internal/jni/NativeHostCallResult");
    if (symbols.hostCallResult == nullptr)
        return false;
    const JniMethod hostCallResultMethods[] = {
        {
            "<init>",
            "(I[Lio/github/leawind/luau/internal/jni/NativeValue;[BJ"
            "Lio/github/leawind/luau/internal/jni/NativeValue;)V",
            &symbols.hostCallResultConstructor,
        },
        {"status", "()I", &symbols.hostCallResultStatus},
        {
            "values",
            "()[Lio/github/leawind/luau/internal/jni/NativeValue;",
            &symbols.hostCallResultValues,
        },
        {"messageUtf8", "()[B", &symbols.hostCallResultMessage},
        {"outputBytes", "()J", &symbols.hostCallResultOutput},
        {
            "errorValue",
            "()Lio/github/leawind/luau/internal/jni/NativeValue;",
            &symbols.hostCallResultErrorValue,
        },
    };
    if (!resolveMethods(env, symbols.hostCallResult, hostCallResultMethods))
        return false;

    symbols.hostFunction = resolveClass(env, "io/github/leawind/luau/v1/api/host/HostFunction");
    if (symbols.hostFunction == nullptr)
        return false;
    symbols.hostFunctionKeepsTableReferences = env->GetMethodID(symbols.hostFunction, "keepsTableReferences", "()Z");
    if (symbols.hostFunctionKeepsTableReferences == nullptr)
        return false;

    symbols.compileConstant = resolveClass(env, "io/github/leawind/luau/v1/api/compile/CompileConstant");
    if (symbols.compileConstant == nullptr)
        return false;
    symbols.compileConstantConstructor = env->GetMethodID(symbols.compileConstant, "<init>", "(J)V");
    if (symbols.compileConstantConstructor == nullptr)
        return false;

    symbols.libraryMemberTypeCallback = resolveClass(env, "io/github/leawind/luau/v1/api/compile/LibraryMemberTypeCallback");
    if (symbols.libraryMemberTypeCallback == nullptr)
        return false;
    symbols.libraryMemberTypeApply = env->GetMethodID(symbols.libraryMemberTypeCallback, "apply", "(Ljava/lang/String;Ljava/lang/String;)I");
    if (symbols.libraryMemberTypeApply == nullptr)
        return false;

    symbols.libraryMemberConstantCallback = resolveClass(env, "io/github/leawind/luau/v1/api/compile/LibraryMemberConstantCallback");
    if (symbols.libraryMemberConstantCallback == nullptr)
        return false;
    symbols.libraryMemberConstantApply = env->GetMethodID(
        symbols.libraryMemberConstantCallback,
        "apply",
        "(Ljava/lang/String;Ljava/lang/String;Lio/github/leawind/luau/v1/api/compile/CompileConstant;)V"
    );
    if (symbols.libraryMemberConstantApply == nullptr)
        return false;

    symbols.map = resolveClass(env, "java/util/Map");
    if (symbols.map == nullptr)
        return false;
    const JniMethod mapMethods[] = {
        {"size", "()I", &symbols.mapSize},
        {"entrySet", "()Ljava/util/Set;", &symbols.mapEntrySet},
    };
    if (!resolveMethods(env, symbols.map, mapMethods))
        return false;

    symbols.mapEntry = resolveClass(env, "java/util/Map$Entry");
    if (symbols.mapEntry == nullptr)
        return false;
    const JniMethod mapEntryMethods[] = {
        {"getKey", "()Ljava/lang/Object;", &symbols.mapEntryKey},
        {"getValue", "()Ljava/lang/Object;", &symbols.mapEntryValue},
    };
    if (!resolveMethods(env, symbols.mapEntry, mapEntryMethods))
        return false;

    symbols.set = resolveClass(env, "java/util/Set");
    if (symbols.set == nullptr)
        return false;
    const JniMethod setMethods[] = {
        {"iterator", "()Ljava/util/Iterator;", &symbols.setIterator},
    };
    if (!resolveMethods(env, symbols.set, setMethods))
        return false;

    symbols.iterator = resolveClass(env, "java/util/Iterator");
    if (symbols.iterator == nullptr)
        return false;
    const JniMethod iteratorMethods[] = {
        {"hasNext", "()Z", &symbols.iteratorHasNext},
        {"next", "()Ljava/lang/Object;", &symbols.iteratorNext},
    };
    if (!resolveMethods(env, symbols.iterator, iteratorMethods))
        return false;

    symbols.optional = resolveClass(env, "java/util/Optional");
    if (symbols.optional == nullptr)
        return false;
    const JniMethod optionalMethods[] = {
        {"isPresent", "()Z", &symbols.optionalIsPresent},
        {"get", "()Ljava/lang/Object;", &symbols.optionalGet},
    };
    if (!resolveMethods(env, symbols.optional, optionalMethods))
        return false;

    symbols.system = resolveClass(env, "java/lang/System");
    if (symbols.system == nullptr)
        return false;
    symbols.systemIdentityHashCode = env->GetStaticMethodID(symbols.system, "identityHashCode", "(Ljava/lang/Object;)I");
    if (symbols.systemIdentityHashCode == nullptr)
        return false;

    symbols.standardCharsets = resolveClass(env, "java/nio/charset/StandardCharsets");
    if (symbols.standardCharsets == nullptr)
        return false;
    jfieldID utf8Field = env->GetStaticFieldID(symbols.standardCharsets, "UTF_8", "Ljava/nio/charset/Charset;");
    if (utf8Field == nullptr)
        return false;
    jobject utf8 = env->GetStaticObjectField(symbols.standardCharsets, utf8Field);
    if (utf8 == nullptr)
        return false;
    symbols.utf8Charset = env->NewGlobalRef(utf8);
    env->DeleteLocalRef(utf8);
    if (symbols.utf8Charset == nullptr)
        return false;

    symbols.debugThread = resolveClass(env, "io/github/leawind/luau/internal/jni/NativeDebugThread");
    if (symbols.debugThread == nullptr)
        return false;
    const JniMethod debugThreadMethods[] = {
        {"<init>", "(JIII)V", &symbols.debugThreadConstructor},
    };
    if (!resolveMethods(env, symbols.debugThread, debugThreadMethods))
        return false;

    symbols.debugFunction = resolveClass(env, "io/github/leawind/luau/internal/jni/NativeDebugFunction");
    if (symbols.debugFunction == nullptr)
        return false;
    const JniMethod debugFunctionMethods[] = {
        {"<init>", "(J[B[BIIII)V", &symbols.debugFunctionConstructor},
        {"handle", "()J", &symbols.debugFunctionHandle},
    };
    if (!resolveMethods(env, symbols.debugFunction, debugFunctionMethods))
        return false;

    symbols.debugValue = resolveClass(env, "io/github/leawind/luau/internal/jni/NativeDebugValue");
    if (symbols.debugValue == nullptr)
        return false;
    const JniMethod debugValueMethods[] = {
        {
            "<init>",
            "(ILio/github/leawind/luau/internal/jni/NativeValue;"
            "Lio/github/leawind/luau/internal/jni/NativeDebugFunction;"
            "Lio/github/leawind/luau/internal/jni/NativeDebugThread;[B[BJ)V",
            &symbols.debugValueConstructor,
        },
        {"kind", "()I", &symbols.debugValueKind},
        {"data", "()Lio/github/leawind/luau/internal/jni/NativeValue;", &symbols.debugValueData},
        {
            "function",
            "()Lio/github/leawind/luau/internal/jni/NativeDebugFunction;",
            &symbols.debugValueFunction,
        },
    };
    if (!resolveMethods(env, symbols.debugValue, debugValueMethods))
        return false;

    symbols.debugVariable = resolveClass(env, "io/github/leawind/luau/internal/jni/NativeDebugVariable");
    if (symbols.debugVariable == nullptr)
        return false;
    const JniMethod debugVariableMethods[] = {
        {"<init>", "([BLio/github/leawind/luau/internal/jni/NativeDebugValue;)V", &symbols.debugVariableConstructor},
    };
    if (!resolveMethods(env, symbols.debugVariable, debugVariableMethods))
        return false;

    symbols.debugFrame = resolveClass(env, "io/github/leawind/luau/internal/jni/NativeDebugFrame");
    if (symbols.debugFrame == nullptr)
        return false;
    const JniMethod debugFrameMethods[] = {
        {
            "<init>",
            "([B[B[B[BIIIIIIZZZLio/github/leawind/luau/internal/jni/NativeDebugFunction;)V",
            &symbols.debugFrameConstructor,
        },
    };
    if (!resolveMethods(env, symbols.debugFrame, debugFrameMethods))
        return false;

    symbols.functionCoverage = resolveClass(env, "io/github/leawind/luau/internal/jni/NativeFunctionCoverage");
    if (symbols.functionCoverage == nullptr)
        return false;
    const JniMethod functionCoverageMethods[] = {
        {"<init>", "([BII[I)V", &symbols.functionCoverageConstructor},
    };
    if (!resolveMethods(env, symbols.functionCoverage, functionCoverageMethods))
        return false;

    symbols.runnable = resolveClass(env, "java/lang/Runnable");
    if (symbols.runnable == nullptr)
        return false;
    symbols.runnableRun = env->GetMethodID(symbols.runnable, "run", "()V");
    if (symbols.runnableRun == nullptr)
        return false;

    return true;
}

const JniSymbols* jniSymbols(JNIEnv* env)
{
    static JniSymbols symbols;
    static std::atomic<bool> resolved{false};
    if (resolved.load(std::memory_order_acquire))
        return &symbols;

    static std::mutex mutex;
    const std::lock_guard<std::mutex> lock(mutex);
    if (resolved.load(std::memory_order_relaxed))
        return &symbols;
    if (!resolveJniSymbols(env, symbols))
    {
        releaseJniSymbols(env, symbols);
        return nullptr;
    }
    resolved.store(true, std::memory_order_release);
    return &symbols;
}

jbyteArray newByteArray(JNIEnv* env, std::string_view bytes)
{
    jbyteArray result = env->NewByteArray(static_cast<jsize>(bytes.size()));
    if (result == nullptr)
        return nullptr;
    if (!bytes.empty())
    {
        env->SetByteArrayRegion(result, 0, static_cast<jsize>(bytes.size()), reinterpret_cast<const jbyte*>(bytes.data()));
    }
    return result;
}

jstring newJavaUtf8String(JNIEnv* env, std::string_view value)
{
    jbyteArray bytes = newByteArray(env, value);
    if (bytes == nullptr)
        return nullptr;

    const JniSymbols* symbols = jniSymbols(env);
    if (symbols == nullptr)
        return nullptr;
    jstring charsetName = env->NewStringUTF("UTF-8");
    if (charsetName == nullptr)
        return nullptr;

    jstring result = static_cast<jstring>(env->NewObject(symbols->string, symbols->stringConstructor, bytes, charsetName));
    env->DeleteLocalRef(charsetName);
    env->DeleteLocalRef(bytes);
    return result;
}

void throwNativeException(JNIEnv* env, const std::string& message)
{
    const JniSymbols* symbols = jniSymbols(env);
    if (symbols == nullptr)
        return;
    jstring javaMessage = newJavaUtf8String(env, message);
    if (javaMessage == nullptr)
        return;
    jthrowable exception = static_cast<jthrowable>(env->NewObject(symbols->exception, symbols->exceptionConstructor, javaMessage));
    env->DeleteLocalRef(javaMessage);
    if (exception != nullptr)
    {
        env->Throw(exception);
        env->DeleteLocalRef(exception);
    }
}

/** Throws an IllegalStateException, for a call the public API documents as such. */
void throwIllegalStateException(JNIEnv* env, const std::string& message)
{
    jclass exceptionClass = env->FindClass("java/lang/IllegalStateException");
    if (exceptionClass == nullptr)
    {
        env->ExceptionClear();
        throwNativeException(env, message);
        return;
    }
    jstring javaMessage = newJavaUtf8String(env, message);
    jmethodID constructor = javaMessage == nullptr ? nullptr : env->GetMethodID(exceptionClass, "<init>", "(Ljava/lang/String;)V");
    if (constructor != nullptr)
    {
        jthrowable exception = static_cast<jthrowable>(env->NewObject(exceptionClass, constructor, javaMessage));
        if (exception != nullptr)
        {
            env->Throw(exception);
            env->DeleteLocalRef(exception);
        }
    }
    if (javaMessage != nullptr)
        env->DeleteLocalRef(javaMessage);
    env->DeleteLocalRef(exceptionClass);
}

template<typename Result, typename Function>
Result guardNativeCall(JNIEnv* env, Function&& function) noexcept
{
    try
    {
        return function();
    }
    catch (const std::exception& exception)
    {
        if (!env->ExceptionCheck())
            throwNativeException(env, std::string("Native Luau failure: ") + exception.what());
    }
    catch (...)
    {
        if (!env->ExceptionCheck())
            throwNativeException(env, "Unknown native Luau failure");
    }
    return nullptr;
}

std::string getUtf8Bytes(JNIEnv* env, jbyteArray value)
{
    if (value == nullptr)
        return {};

    const jsize size = env->GetArrayLength(value);
    std::string result(static_cast<size_t>(size), '\0');
    if (size > 0)
        env->GetByteArrayRegion(value, 0, size, reinterpret_cast<jbyte*>(result.data()));
    return result;
}

bool isValidUtf8(std::string_view value)
{
    size_t index = 0;
    while (index < value.size())
    {
        const auto first = static_cast<unsigned char>(value[index]);
        if (first <= 0x7f)
        {
            ++index;
            continue;
        }

        size_t continuationCount = 0;
        unsigned char secondMinimum = 0x80;
        unsigned char secondMaximum = 0xbf;
        if (first >= 0xc2 && first <= 0xdf)
            continuationCount = 1;
        else if (first >= 0xe0 && first <= 0xef)
        {
            continuationCount = 2;
            if (first == 0xe0)
                secondMinimum = 0xa0;
            else if (first == 0xed)
                secondMaximum = 0x9f;
        }
        else if (first >= 0xf0 && first <= 0xf4)
        {
            continuationCount = 3;
            if (first == 0xf0)
                secondMinimum = 0x90;
            else if (first == 0xf4)
                secondMaximum = 0x8f;
        }
        else
            return false;

        if (index + continuationCount >= value.size())
            return false;
        const auto second = static_cast<unsigned char>(value[index + 1]);
        if (second < secondMinimum || second > secondMaximum)
            return false;
        for (size_t continuation = 2; continuation <= continuationCount; ++continuation)
        {
            const auto byte = static_cast<unsigned char>(value[index + continuation]);
            if (byte < 0x80 || byte > 0xbf)
                return false;
        }
        index += continuationCount + 1;
    }
    return true;
}

bool readNamedByteArrays(
    JNIEnv* env,
    jobjectArray namesUtf8,
    jobjectArray values,
    std::unordered_map<std::string, std::string>& output,
    std::vector<std::string>& orderedNames
)
{
    if (namesUtf8 == nullptr || values == nullptr)
    {
        throwNativeException(env, "Native module arrays must not be null");
        return false;
    }
    const jsize count = env->GetArrayLength(namesUtf8);
    if (env->ExceptionCheck())
        return false;
    if (count <= 0 || count > 64 || env->GetArrayLength(values) != count)
    {
        throwNativeException(env, "Native module arrays must have equal lengths between 1 and 64");
        return false;
    }

    output.reserve(static_cast<size_t>(count));
    orderedNames.reserve(static_cast<size_t>(count));
    for (jsize index = 0; index < count; ++index)
    {
        auto nameBytes = static_cast<jbyteArray>(env->GetObjectArrayElement(namesUtf8, index));
        auto valueBytes = static_cast<jbyteArray>(env->GetObjectArrayElement(values, index));
        if (env->ExceptionCheck() || nameBytes == nullptr || valueBytes == nullptr)
        {
            if (nameBytes != nullptr)
                env->DeleteLocalRef(nameBytes);
            if (valueBytes != nullptr)
                env->DeleteLocalRef(valueBytes);
            if (!env->ExceptionCheck())
                throwNativeException(env, "Native module entries must not be null");
            return false;
        }

        std::string name = getUtf8Bytes(env, nameBytes);
        std::string value = getUtf8Bytes(env, valueBytes);
        env->DeleteLocalRef(nameBytes);
        env->DeleteLocalRef(valueBytes);
        if (env->ExceptionCheck())
            return false;
        if (name.empty() || name.size() > 256 || !isValidUtf8(name) || name.find('\0') != std::string::npos)
        {
            throwNativeException(env, "Native module name is invalid");
            return false;
        }
        if (!output.emplace(name, std::move(value)).second)
        {
            throwNativeException(env, "Duplicate native module name: " + name);
            return false;
        }
        orderedNames.push_back(std::move(name));
    }
    return true;
}

/**
 * Bounds the error text a result carries without rewriting it.
 *
 * A message longer than the bound is cut at a UTF-8 boundary; nothing is appended, so what the host
 * reads is a prefix of the text Luau produced rather than a marker upstream never emits. The value
 * the error carries is not affected.
 */
std::string boundedErrorMessage(std::string_view message)
{
    if (message.size() <= ERROR_MAX_BYTES)
        return std::string(message);

    size_t length = ERROR_MAX_BYTES;
    while (length > 0 && (static_cast<unsigned char>(message[length]) & 0xc0) == 0x80)
        --length;
    return std::string(message.substr(0, length));
}

std::string luaError(lua_State* state)
{
    const int type = lua_type(state, -1);
    if (type != LUA_TSTRING && type != LUA_TNUMBER)
        return std::string("Luau error of type ") + lua_typename(state, type);

    // A number is converted in place, so its text is read from a copy and the error value on the
    // stack keeps its type.
    const bool converted = type == LUA_TNUMBER;
    if (converted && !lua_checkstack(state, 1))
        return std::string("Luau error of type ") + lua_typename(state, type);
    if (converted)
        lua_pushvalue(state, -1);

    size_t length = 0;
    const char* message = lua_tolstring(state, -1, &length);
    // The raw upstream text; the result object bounds it once, at the boundary into Java.
    const std::string result = message == nullptr ? std::string("Luau error of type ") + lua_typename(state, type) : std::string(message, length);
    if (converted)
        lua_pop(state, 1);
    return result;
}

std::string debugModuleName(const NativeScriptInstance& instance, const char* source)
{
    if (source == nullptr || source[0] == '\0')
        return instance.rootModuleName;

    std::string name(source);
    if (instance.moduleBytecodes.find(name) != instance.moduleBytecodes.end())
        return name;
    if ((name[0] == '=' || name[0] == '@') && instance.moduleBytecodes.find(name.substr(1)) != instance.moduleBytecodes.end())
        return name.substr(1);
    return name;
}

std::string debugFunctionName(const char* name)
{
    if (name == nullptr)
        return {};

    constexpr size_t MAX_FUNCTION_NAME_BYTES = 256;
    const size_t length = std::strlen(name);
    if (length <= MAX_FUNCTION_NAME_BYTES)
        return std::string(name, length);

    size_t truncatedLength = MAX_FUNCTION_NAME_BYTES;
    while (truncatedLength > 0 && (static_cast<unsigned char>(name[truncatedLength]) & 0xc0) == 0x80)
        --truncatedLength;
    return std::string(name, truncatedLength);
}

void appendDebugStackFrames(NativeScriptInstance& instance, lua_State* state)
{
    if (!instance.pauseSnapshot.has_value())
        return;

    PauseSnapshot& snapshot = *instance.pauseSnapshot;
    constexpr size_t MAX_STACK_FRAMES = 256;
    // The depth is the upstream lua_stackdepth, so it stays comparable with the debugger's own depth
    // queries and with a stack trace even when the captured list is capped.
    snapshot.stackDepth += static_cast<size_t>(lua_stackdepth(state));
    for (int level = 0;; ++level)
    {
        lua_Debug frame{};
        if (lua_getinfo(state, level, "nsl", &frame) == 0)
            break;
        if (snapshot.stackFrames.size() >= MAX_STACK_FRAMES)
            continue;

        // A frame written in native code keeps its place in the list; it reports the source Luau
        // gives it and no current line, exactly as lua_getinfo reports it.
        DebugStackFrame captured{debugModuleName(instance, frame.source), debugFunctionName(frame.name), frame.currentline};
        if (snapshot.line == 0 && frame.currentline > 0)
        {
            snapshot.moduleName = captured.moduleName;
            snapshot.line = captured.line;
        }
        snapshot.stackFrames.push_back(std::move(captured));
    }
}

/** The number of call frames a thread holds, as the upstream {@code lua_stackdepth} reports it. */
size_t debugStackDepth(lua_State* state)
{
    return static_cast<size_t>(lua_stackdepth(state));
}

void clearSingleStep(NativeScriptInstance& instance)
{
    instance.stepMode = StepMode::None;
    instance.stepStartModule.clear();
    instance.stepStartLine = 0;
    instance.stepStartDepth = 0;
    instance.stepActiveThread = nullptr;
    instance.stepDormantDepth = 0;
}

/**
 * Clears everything one settled invocation left behind, so the VM stays usable after it. Upstream
 * keeps the state usable after a failed call too; only the thread that ran is reset.
 */
void settleFailedExecution(NativeScriptInstance& instance)
{
    lua_resetthread(instance.thread);
    instance.loadingModules.clear();
    instance.pauseSnapshot.reset();
    instance.pausedThreads.clear();
    instance.releaseDebugFunctions();
    instance.paused = false;
    instance.skipBreakpointOnce = false;
    instance.activeOperation = ActiveOperation::None;
    instance.currentHostContext = nullptr;
    instance.clearLastResult();
    instance.context.pauseRequested.store(false);
    instance.context.terminateRequested.store(false);
    clearSingleStep(instance);
}

void appendPausedParent(NativeScriptInstance& instance, lua_State* child, lua_State* parent)
{
    if (!instance.paused || instance.pausedThreads.empty() || instance.pausedThreads.back() != child || parent == child)
        return;

    instance.pausedThreads.push_back(parent);
    appendDebugStackFrames(instance, parent);
}

bool pauseForDebugger(lua_State* state, int reason)
{
    auto* instance = static_cast<NativeScriptInstance*>(lua_getthreaddata(state));
    if (instance == nullptr || instance->activeOperation == ActiveOperation::None)
        return false;

    PauseSnapshot snapshot;
    snapshot.reason = reason;
    instance->pauseSnapshot = std::move(snapshot);
    appendDebugStackFrames(*instance, state);
    PauseSnapshot& captured = *instance->pauseSnapshot;
    if (captured.line == 0 && reason != PAUSE_REASON_HOST_INTERRUPT)
    {
        // Luau refused no pause: it could not name the location. Keep the request pending instead of
        // dropping it silently, which is what upstream's unconditional lua_break would do.
        instance->pauseSnapshot.reset();
        if (reason == PAUSE_REASON_REQUESTED)
            instance->context.pauseRequested.store(true);
        return false;
    }
    if (captured.line == 0)
    {
        // A host interrupt suspends the resume wherever the safepoint sits, even when no Luau frame
        // carries a line. The break itself is the location, which is what the native frame line -1
        // reports.
        captured.moduleName = instance->rootModuleName;
        captured.line = -1;
    }

    instance->paused = true;
    instance->pausedThreads.clear();
    instance->pausedThreads.push_back(state);
    lua_singlestep(state, false);
    clearSingleStep(*instance);
    lua_break(state);
    return true;
}

void debuggerBreak(lua_State* state, lua_Debug* debug)
{
    auto* instance = static_cast<NativeScriptInstance*>(lua_getthreaddata(state));
    if (instance == nullptr)
        return;
    if (instance->skipBreakpointOnce)
        instance->skipBreakpointOnce = false;
    else
        pauseForDebugger(state, PAUSE_REASON_BREAKPOINT);
    hostDebugBreak(state, debug == nullptr ? -1 : debug->currentline);
}

void debuggerStep(lua_State* state, lua_Debug* debug)
{
    auto* instance = static_cast<NativeScriptInstance*>(lua_getthreaddata(state));
    if (instance == nullptr)
        return;
    if (instance->stepMode == StepMode::None)
    {
        // A thread the host put into single-step mode pauses on every instruction it runs.
        if (instance->debugState.singleStepThreads.find(state) != instance->debugState.singleStepThreads.end())
            pauseForDebugger(state, PAUSE_REASON_STEP);
    }
    else
    {
        stepDebugger(state, *instance);
    }
    hostDebugStep(state, debug == nullptr ? -1 : debug->currentline);
}

void stepDebugger(lua_State* state, NativeScriptInstance& instance)
{
    lua_Debug frame{};
    if (lua_getinfo(state, 0, "sl", &frame) == 0 || frame.currentline <= 0)
        return;
    const std::string moduleName = debugModuleName(instance, frame.source);
    const bool changedLocation = moduleName != instance.stepStartModule || frame.currentline != instance.stepStartLine;

    bool shouldPause = false;
    if (instance.stepMode == StepMode::Into)
        shouldPause = changedLocation;
    else if (state == instance.stepActiveThread)
    {
        const size_t depth = debugStackDepth(state) + instance.stepDormantDepth;
        if (instance.stepMode == StepMode::Over)
            shouldPause = depth < instance.stepStartDepth || (depth == instance.stepStartDepth && changedLocation);
        else if (instance.stepMode == StepMode::Out)
            shouldPause = depth < instance.stepStartDepth;
    }

    if (shouldPause)
        pauseForDebugger(state, PAUSE_REASON_STEP);
}

void debuggerInterrupt(lua_State* state, lua_Debug* debug)
{
    auto* instance = static_cast<NativeScriptInstance*>(lua_getthreaddata(state));
    if (instance == nullptr)
        return;
    lua_State* suspended = debug == nullptr ? nullptr : static_cast<lua_State*>(debug->userdata);
    if (suspended != nullptr)
        appendPausedParent(*instance, suspended, state);
    hostDebugInterrupt(state, suspended);
}

void applyModuleBreakpoints(NativeScriptInstance& instance, lua_State* state, const std::string& moduleName, int closureIndex)
{
    const auto configured = instance.breakpoints.find(moduleName);
    if (configured == instance.breakpoints.end())
        return;

    const int absoluteIndex = lua_absindex(state, closureIndex);
    for (int line : configured->second)
        lua_breakpoint(state, absoluteIndex, line, true);
}

void rememberModuleClosure(NativeScriptInstance& instance, lua_State* state, const std::string& moduleName, int closureIndex)
{
    const int absoluteIndex = lua_absindex(state, closureIndex);
    applyModuleBreakpoints(instance, state, moduleName, absoluteIndex);
    const int reference = lua_ref(state, absoluteIndex);
    if (const auto existing = instance.moduleClosureRefs.find(moduleName); existing != instance.moduleClosureRefs.end())
    {
        lua_unref(state, existing->second);
        existing->second = reference;
    }
    else
        instance.moduleClosureRefs.emplace(moduleName, reference);
}

int finishSourceModule(lua_State* state, NativeScriptInstance& instance, lua_State* moduleThread, const std::string& moduleName, int executionStatus)
{
    if (executionStatus == LUA_BREAK)
    {
        appendPausedParent(instance, moduleThread, state);
        return lua_break(state);
    }
    if (executionStatus != LUA_OK)
    {
        std::string errorMessage;
        if (executionStatus == LUA_YIELD)
            errorMessage = "Required module cannot yield: " + moduleName;
        else
            errorMessage = "Error while running required module " + moduleName + ": " + luaError(moduleThread);
        instance.loadingModules.erase(moduleName);
        lua_pop(state, 1);
        luaL_error(state, "%s", errorMessage.c_str());
    }
    if (lua_gettop(moduleThread) != 1)
    {
        const std::string errorMessage = "Required module must return exactly one value: " + moduleName;
        instance.loadingModules.erase(moduleName);
        lua_pop(state, 1);
        luaL_error(state, "%s", errorMessage.c_str());
    }

    instance.loadingModules.erase(moduleName);
    lua_xmove(moduleThread, state, 1);
    lua_remove(state, -2);
    const int reference = lua_ref(state, -1);
    instance.moduleCache.emplace(moduleName, reference);
    return 1;
}

int continueSourceModule(lua_State* state, int)
{
    auto* instance = static_cast<NativeScriptInstance*>(lua_getthreaddata(state));
    if (instance == nullptr)
        luaL_error(state, "%s", "Luau require context is unavailable");
    if (lua_gettop(state) < 2 || lua_type(state, 1) != LUA_TSTRING || lua_type(state, -1) != LUA_TTHREAD)
        luaL_error(state, "%s", "Luau require continuation state is invalid");

    size_t nameLength = 0;
    const char* nameBytes = lua_tolstring(state, 1, &nameLength);
    const std::string moduleName(nameBytes == nullptr ? "" : nameBytes, nameLength);
    lua_State* moduleThread = lua_tothread(state, -1);
    return finishSourceModule(state, *instance, moduleThread, moduleName, lua_status(moduleThread));
}

int requireSourceModule(lua_State* state)
{
    auto* instance = static_cast<NativeScriptInstance*>(lua_getthreaddata(state));
    if (instance == nullptr)
        luaL_error(state, "%s", "Luau require context is unavailable");
    if (lua_gettop(state) != 1 || lua_type(state, 1) != LUA_TSTRING)
        luaL_error(state, "%s", "require expects exactly one string module name");

    size_t nameLength = 0;
    const char* nameBytes = lua_tolstring(state, 1, &nameLength);
    const std::string_view nameView(nameBytes == nullptr ? "" : nameBytes, nameLength);
    if (!isValidUtf8(nameView) || nameView.find('\0') != std::string_view::npos)
    {
        luaL_error(state, "%s", "require module name must be valid UTF-8 without NUL");
    }
    const std::string moduleName(nameView);

    if (const auto cached = instance->moduleCache.find(moduleName); cached != instance->moduleCache.end())
    {
        lua_getref(state, cached->second);
        return 1;
    }
    if (instance->loadingModules.find(moduleName) != instance->loadingModules.end())
    {
        const std::string message = "Circular module dependency while requiring: " + moduleName;
        luaL_error(state, "%s", message.c_str());
    }

    const auto module = instance->moduleBytecodes.find(moduleName);
    if (module == instance->moduleBytecodes.end())
    {
        if (pushHostModule(state, instance, moduleName))
        {
            const int reference = lua_ref(state, -1);
            instance->moduleCache.emplace(moduleName, reference);
            return 1;
        }
        const std::string message = "Module is not registered in this program: " + moduleName;
        luaL_error(state, "%s", message.c_str());
    }

    instance->loadingModules.insert(moduleName);
    lua_State* globalState = lua_mainthread(state);
    lua_State* moduleThread = lua_newthread(globalState);
    lua_xmove(globalState, state, 1);
    if (instance->sandboxed)
        luaL_sandboxthread(moduleThread);
    lua_setthreaddata(moduleThread, instance);

    const int loadStatus = luau_load(moduleThread, moduleName.c_str(), module->second.data(), module->second.size(), 0);
    if (loadStatus != LUA_OK)
    {
        const std::string errorMessage = "Failed to load required module " + moduleName + ": " + luaError(moduleThread);
        instance->loadingModules.erase(moduleName);
        lua_pop(state, 1);
        luaL_error(state, "%s", errorMessage.c_str());
    }
    rememberModuleClosure(*instance, moduleThread, moduleName, -1);

    lua_singlestep(moduleThread, instance->stepMode != StepMode::None);
    const int executionStatus = lua_resume(moduleThread, state, 0);
    return finishSourceModule(state, *instance, moduleThread, moduleName, executionStatus);
}

jobject newNativeValue(
    JNIEnv* env,
    int kind,
    bool booleanValue = false,
    double numberValue = 0.0,
    jfloat x = 0.0f,
    jfloat y = 0.0f,
    jfloat z = 0.0f,
    std::optional<std::string_view> bytes = std::nullopt,
    jobjectArray elements = nullptr,
    jobjectArray keys = nullptr,
    jlong reference = 0,
    jint identity = 0,
    jobject metatable = nullptr
)
{
    const JniSymbols* symbols = jniSymbols(env);
    if (symbols == nullptr)
        return nullptr;

    jbyteArray byteValue = nullptr;
    if (bytes.has_value())
    {
        byteValue = newByteArray(env, *bytes);
        if (byteValue == nullptr)
            return nullptr;
    }

    // Only a table carries a metatable, and only the debugger's data snapshot builds one, so the
    // full constructor is the exception.
    jobject result = metatable == nullptr ? env->NewObject(
                                                symbols->nativeValue,
                                                symbols->nativeValueConstructor,
                                                static_cast<jint>(kind),
                                                static_cast<jboolean>(booleanValue),
                                                static_cast<jdouble>(numberValue),
                                                static_cast<jfloat>(x),
                                                static_cast<jfloat>(y),
                                                static_cast<jfloat>(z),
                                                reference,
                                                identity,
                                                byteValue,
                                                elements,
                                                keys
                                            )
                                          : env->NewObject(
                                                symbols->nativeValue,
                                                symbols->nativeValueFullConstructor,
                                                static_cast<jint>(kind),
                                                static_cast<jboolean>(booleanValue),
                                                static_cast<jdouble>(numberValue),
                                                static_cast<jfloat>(x),
                                                static_cast<jfloat>(y),
                                                static_cast<jfloat>(z),
                                                reference,
                                                identity,
                                                byteValue,
                                                elements,
                                                keys,
                                                metatable,
                                                static_cast<jobject>(nullptr)
                                            );
    if (byteValue != nullptr)
        env->DeleteLocalRef(byteValue);
    return result;
}

/** Encodes a value the host holds through a handle: one registry slot of one VM. */
jobject newNativeReference(JNIEnv* env, int kind, jlong reference)
{
    return newNativeValue(env, kind, false, 0.0, 0.0f, 0.0f, 0.0f, std::nullopt, nullptr, nullptr, reference);
}

struct ValueCodecContext
{
    size_t nodes = 0;
    size_t stringBytes = 0;
    size_t bufferBytes = 0;
    size_t totalBytes = 0;
    bool limitExceeded = false;
    bool allowReferences = true;
    // Set while the values of one host call are decoded: a table the host pushed reaches the host
    // again as the data it holds.
    bool hostArguments = false;
    // A data copy keeps the entries of a table that carries a metatable; only the debugger and the
    // data view of a table handle ask for one.
    bool forceDataTables = false;
    // A debug read copies a table's metatable as data next to the table, so a paused program's
    // object graph stays inspectable.
    bool debugSnapshot = false;
    // A host function that keeps the tables it receives declares it, so every table it is given
    // crosses as a reference instead of a copy.
    bool forceTableReferences = false;
    // One reference per table or buffer of this conversion, so a value that appears twice is one
    // handle.
    std::unordered_map<const void*, int64_t> tableReferences;
    // The VM a push is filling, and the tables already pushed into it by identity.
    lua_State* pushOwner = nullptr;
    std::unordered_map<int, int> pushedTables;

    ValueCodecContext() = default;
    ValueCodecContext(const ValueCodecContext&) = delete;
    ValueCodecContext& operator=(const ValueCodecContext&) = delete;

    ~ValueCodecContext()
    {
        if (pushOwner != nullptr)
        {
            for (const auto& entry : pushedTables)
                lua_unref(pushOwner, entry.second);
        }
    }
    std::string error;
    std::unordered_set<const void*> activeTables;

    bool visit(size_t depth)
    {
        if (depth > VALUE_MAX_DEPTH)
            return fail("Luau value exceeds maximum depth " + std::to_string(VALUE_MAX_DEPTH), true);
        if (++nodes > VALUE_MAX_NODES)
            return fail("Luau value exceeds maximum node count " + std::to_string(VALUE_MAX_NODES), true);
        return true;
    }

    bool addStringBytes(size_t count)
    {
        return addBytes("string", stringBytes, count, VALUE_MAX_STRING_BYTES);
    }

    bool addBufferBytes(size_t count)
    {
        return addBytes("buffer", bufferBytes, count, VALUE_MAX_BUFFER_BYTES);
    }

    bool addVectorBytes()
    {
        return addTotalBytes(VALUE_VECTOR_BYTES);
    }

    bool fail(std::string message, bool isLimit = false)
    {
        if (error.empty())
        {
            error = std::move(message);
            limitExceeded = isLimit;
        }
        return false;
    }

private:
    bool addBytes(std::string_view kind, size_t& current, size_t count, size_t maximum)
    {
        if (count > maximum - std::min(current, maximum))
            return fail("Luau value exceeds maximum " + std::string(kind) + " byte count " + std::to_string(maximum), true);
        if (!addTotalBytes(count))
            return false;
        current += count;
        return true;
    }

    bool addTotalBytes(size_t count)
    {
        if (count > VALUE_MAX_TOTAL_BYTES - std::min(totalBytes, VALUE_MAX_TOTAL_BYTES))
            return fail("Luau value exceeds maximum total byte count " + std::to_string(VALUE_MAX_TOTAL_BYTES), true);
        totalBytes += count;
        return true;
    }
};

struct ActiveTableGuard
{
    ValueCodecContext& context;
    const void* table;

    ~ActiveTableGuard()
    {
        context.activeTables.erase(table);
    }
};

jobject convertValue(JNIEnv* env, lua_State* state, int index, ValueCodecContext& context, size_t depth);

jobject convertTable(JNIEnv* env, lua_State* state, int index, ValueCodecContext& context, size_t depth);

/**
 * Hands the table itself over as a handle.
 *
 * <p>A host table, a table that carries a metatable and a table already being converted (a cycle) are
 * reference values: copying them would lose the identity the script sees, and a copy of a cycle is
 * not representable at all. One conversion keeps one reference per table, so a table that appears
 * twice arrives as two handles to the same value.
 */
jobject convertTableReference(JNIEnv* env, lua_State* state, int tableIndex, ValueCodecContext& context)
{
    auto* instance = static_cast<NativeScriptInstance*>(lua_getthreaddata(state));
    if (instance == nullptr)
    {
        context.fail("Luau table references need a script instance");
        return nullptr;
    }

    const void* pointer = lua_topointer(state, tableIndex);
    const auto existing = context.tableReferences.find(pointer);
    if (existing != context.tableReferences.end())
        return newNativeReference(env, VALUE_TABLE_REFERENCE, existing->second);

    const int64_t reference = instance->retainReference(state, tableIndex);
    if (reference == 0)
    {
        context.fail("Failed to retain a Luau table");
        return nullptr;
    }
    context.tableReferences.emplace(pointer, reference);
    return newNativeReference(env, VALUE_TABLE_REFERENCE, reference);
}

/**
 * Hands the buffer itself over as a handle.
 *
 * <p>A buffer is mutable and a script reads and writes it in place, so a copy would lose both its
 * identity and every change the script makes. One conversion keeps one reference per buffer, so a
 * buffer that appears twice arrives as two handles to the same value.
 */
jobject convertBufferReference(JNIEnv* env, lua_State* state, int bufferIndex, ValueCodecContext& context)
{
    auto* instance = static_cast<NativeScriptInstance*>(lua_getthreaddata(state));
    if (instance == nullptr)
    {
        context.fail("Luau buffer references need a script instance");
        return nullptr;
    }

    const void* pointer = lua_topointer(state, bufferIndex);
    const auto existing = context.tableReferences.find(pointer);
    if (existing != context.tableReferences.end())
        return newNativeReference(env, VALUE_BUFFER_REFERENCE, existing->second);

    const int64_t reference = instance->retainReference(state, bufferIndex);
    if (reference == 0)
    {
        context.fail("Failed to retain a Luau buffer");
        return nullptr;
    }
    context.tableReferences.emplace(pointer, reference);
    return newNativeReference(env, VALUE_BUFFER_REFERENCE, reference);
}

jobject convertTable(JNIEnv* env, lua_State* state, int index, ValueCodecContext& context, size_t depth)
{
    const int tableIndex = lua_absindex(state, index);
    const bool hasMetatable = lua_getmetatable(state, tableIndex) != 0;
    if (hasMetatable)
        lua_pop(state, 1);
    const bool active = context.activeTables.count(lua_topointer(state, tableIndex)) != 0;
    // A host table reaches a host call as the data it holds, because the host owns what is in it; a
    // script table keeps its metatable on the Luau side. Where a table came from is recorded when
    // the host pushes it, not read from its readonly flag, which a host may turn off.
    auto* tableInstance = static_cast<NativeScriptInstance*>(lua_getthreaddata(state));
    // A host function that declared it keeps the tables it receives overrides where a table came
    // from: it asked for the table itself, not for the data it holds.
    const bool hostTable = hasMetatable && !context.forceTableReferences && context.hostArguments && tableInstance != nullptr &&
                           tableInstance->isHostTable(state, tableIndex);
    if (!hostTable && (hasMetatable || active || context.forceTableReferences))
    {
        if (context.allowReferences && !context.forceDataTables)
            return convertTableReference(env, state, tableIndex, context);
        if (!context.allowReferences)
        {
            context.fail(
                active ? "Cyclic Luau tables cannot cross a one-shot execution boundary"
                       : "Luau tables with metatables cannot cross a one-shot execution boundary"
            );
            return nullptr;
        }
        if (active || context.forceTableReferences)
        {
            context.fail("Cyclic Luau tables cannot cross a one-shot execution boundary");
            return nullptr;
        }
        // A forced data copy of a table that carries a metatable copies the entries only.
    }

    const void* tablePointer = lua_topointer(state, tableIndex);
    if (!context.activeTables.insert(tablePointer).second)
    {
        context.fail("Cyclic Luau tables cannot cross the value boundary");
        return nullptr;
    }
    ActiveTableGuard activeGuard{context, tablePointer};

    const JniSymbols* symbols = jniSymbols(env);
    if (symbols == nullptr)
        return nullptr;

    std::vector<jobject> keys;
    std::vector<jobject> elements;
    lua_pushnil(state);
    while (lua_next(state, tableIndex) != 0)
    {
        if (keys.size() >= VALUE_MAX_NODES)
        {
            lua_pop(state, 2);
            context.fail("Luau value exceeds maximum node count " + std::to_string(VALUE_MAX_NODES), true);
            break;
        }
        jobject key = convertValue(env, state, -2, context, depth + 1);
        if (key == nullptr)
        {
            lua_pop(state, 2);
            break;
        }
        jobject element = convertValue(env, state, -1, context, depth + 1);
        if (element == nullptr)
        {
            env->DeleteLocalRef(key);
            lua_pop(state, 2);
            break;
        }
        keys.push_back(key);
        elements.push_back(element);
        lua_pop(state, 1);
        if (env->ExceptionCheck())
            break;
    }

    if (keys.size() != elements.size() || (!context.error.empty() && keys.empty() && elements.empty()))
    {
        for (jobject key : keys)
            env->DeleteLocalRef(key);
        for (jobject element : elements)
            env->DeleteLocalRef(element);
        return nullptr;
    }
    if (!context.error.empty())
    {
        for (jobject key : keys)
            env->DeleteLocalRef(key);
        for (jobject element : elements)
            env->DeleteLocalRef(element);
        return nullptr;
    }

    const jsize count = static_cast<jsize>(keys.size());
    jobjectArray keyArray = env->NewObjectArray(count, symbols->nativeValue, nullptr);
    jobjectArray elementArray = keyArray == nullptr ? nullptr : env->NewObjectArray(count, symbols->nativeValue, nullptr);
    if (keyArray == nullptr || elementArray == nullptr)
    {
        if (keyArray != nullptr)
            env->DeleteLocalRef(keyArray);
        if (elementArray != nullptr)
            env->DeleteLocalRef(elementArray);
        for (jobject key : keys)
            env->DeleteLocalRef(key);
        for (jobject element : elements)
            env->DeleteLocalRef(element);
        return nullptr;
    }
    for (jsize position = 0; position < count; ++position)
    {
        env->SetObjectArrayElement(keyArray, position, keys[static_cast<size_t>(position)]);
        env->SetObjectArrayElement(elementArray, position, elements[static_cast<size_t>(position)]);
    }
    for (jobject key : keys)
        env->DeleteLocalRef(key);
    for (jobject element : elements)
        env->DeleteLocalRef(element);
    if (env->ExceptionCheck())
    {
        env->DeleteLocalRef(keyArray);
        env->DeleteLocalRef(elementArray);
        return nullptr;
    }

    // The debugger's data snapshot keeps the table's metatable as a data copy of its own entries, so
    // a paused program's object stays readable instead of turning into an opaque reference.
    jobject metatable = nullptr;
    if (context.debugSnapshot && lua_getmetatable(state, tableIndex))
    {
        metatable = convertValue(env, state, -1, context, depth + 1);
        lua_pop(state, 1);
        if (metatable == nullptr)
        {
            env->DeleteLocalRef(keyArray);
            env->DeleteLocalRef(elementArray);
            return nullptr;
        }
    }
    jobject result = newNativeValue(env, VALUE_TABLE, false, 0.0, 0.0f, 0.0f, 0.0f, std::nullopt, elementArray, keyArray, 0, 0, metatable);
    if (metatable != nullptr)
        env->DeleteLocalRef(metatable);
    env->DeleteLocalRef(keyArray);
    env->DeleteLocalRef(elementArray);
    return result;
}

jobject convertValue(JNIEnv* env, lua_State* state, int index, ValueCodecContext& context, size_t depth)
{
    if (!context.visit(depth))
        return nullptr;

    switch (lua_type(state, index))
    {
    case LUA_TNIL:
        return newNativeValue(env, VALUE_NIL);
    case LUA_TBOOLEAN:
        return newNativeValue(env, VALUE_BOOLEAN, lua_toboolean(state, index) != 0);
    case LUA_TNUMBER:
        return newNativeValue(env, VALUE_NUMBER, false, lua_tonumber(state, index));
    case LUA_TSTRING:
    {
        size_t length = 0;
        const char* value = lua_tolstring(state, index, &length);
        // A Luau string is a byte string, so the bytes travel as they are; the value model names the
        // ones whose bytes are text.
        const std::string_view stringValue(value == nullptr ? "" : value, length);
        if (!context.addStringBytes(length))
            return nullptr;
        return newNativeValue(env, VALUE_STRING, false, 0.0, 0.0f, 0.0f, 0.0f, stringValue);
    }
    case LUA_TBUFFER:
    {
        if (context.allowReferences && !context.forceDataTables)
            return convertBufferReference(env, state, index, context);
        size_t length = 0;
        const auto* value = static_cast<const char*>(lua_tobuffer(state, index, &length));
        if (!context.addBufferBytes(length))
            return nullptr;
        return newNativeValue(env, VALUE_BUFFER, false, 0.0, 0.0f, 0.0f, 0.0f, std::string_view(value == nullptr ? "" : value, length));
    }
    case LUA_TVECTOR:
    {
        const LUA_VECTOR_TYPE* components = lua_tovector(state, index);
        if (components == nullptr)
        {
            context.fail("Luau vector components are unavailable");
            return nullptr;
        }
        if (!context.addVectorBytes())
            return nullptr;
        return newNativeValue(env, VALUE_VECTOR, false, 0.0, components[0], components[1], components[2]);
    }
    case LUA_TTABLE:
        return convertTable(env, state, index, context, depth);
    case LUA_TFUNCTION:
    {
        // A function is a reference value upstream: the host keeps the closure itself, not a copy.
        if (!context.allowReferences)
        {
            context.fail("A one-shot execution cannot hand out a function");
            return nullptr;
        }
        auto* instance = static_cast<NativeScriptInstance*>(lua_getthreaddata(state));
        if (instance == nullptr)
        {
            context.fail("Luau functions can only cross a script instance boundary");
            return nullptr;
        }
        const int64_t reference = instance->retainReference(state, index);
        if (reference == 0)
        {
            context.fail("Failed to retain a Luau function");
            return nullptr;
        }
        return newNativeReference(env, VALUE_FUNCTION_REFERENCE, reference);
    }
    default:
        context.fail(std::string("Unsupported Luau value type: ") + lua_typename(state, lua_type(state, index)));
        return nullptr;
    }
}

// Pushes the closure that a host function travels as. The closure carries the handle of the Java
// function, so a call reaches it directly and the value needs no registry path.
bool pushHostFunction(lua_State* state, NativeScriptInstance* instance, JNIEnv* env, jobject function)
{
    auto handle = std::make_unique<HostFunctionHandle>();
    handle->function = env->NewGlobalRef(function);
    if (handle->function == nullptr)
        return false;
    instance->hostFunctions.push_back(std::move(handle));
    lua_pushlightuserdata(state, instance->hostFunctions.back().get());
    lua_pushcclosurek(state, invokeHostFunction, "host", 1, nullptr);
    return true;
}

bool pushNativeValue(JNIEnv* env, lua_State* state, jobject value, ValueCodecContext& context, size_t depth)
{
    if (!context.visit(depth))
        return false;
    const JniSymbols* symbols = jniSymbols(env);
    if (symbols == nullptr)
        return false;
    const jmethodID kindMethod = symbols->nativeValueKind;
    const jmethodID booleanMethod = symbols->nativeValueBoolean;
    const jmethodID numberMethod = symbols->nativeValueNumber;
    const jmethodID xMethod = symbols->nativeValueX;
    const jmethodID yMethod = symbols->nativeValueY;
    const jmethodID zMethod = symbols->nativeValueZ;
    const jmethodID bytesMethod = symbols->nativeValueBytes;
    const jmethodID elementsMethod = symbols->nativeValueElements;
    const jmethodID keysMethod = symbols->nativeValueKeys;

    const jint kind = env->CallIntMethod(value, kindMethod);
    if (env->ExceptionCheck())
        return false;
    switch (kind)
    {
    case VALUE_NIL:
        lua_pushnil(state);
        return true;
    case VALUE_BOOLEAN:
        lua_pushboolean(state, env->CallBooleanMethod(value, booleanMethod));
        return !env->ExceptionCheck();
    case VALUE_NUMBER:
        lua_pushnumber(state, env->CallDoubleMethod(value, numberMethod));
        return !env->ExceptionCheck();
    case VALUE_VECTOR:
    {
        const jfloat x = env->CallFloatMethod(value, xMethod);
        const jfloat y = env->CallFloatMethod(value, yMethod);
        const jfloat z = env->CallFloatMethod(value, zMethod);
        if (env->ExceptionCheck())
            return false;
        if (!context.addVectorBytes())
            return false;
        lua_pushvector(state, x, y, z);
        return true;
    }
    case VALUE_STRING:
    case VALUE_BUFFER:
    {
        auto bytes = static_cast<jbyteArray>(env->CallObjectMethod(value, bytesMethod));
        if (env->ExceptionCheck() || bytes == nullptr)
            return false;
        const std::string stringValue = getUtf8Bytes(env, bytes);
        env->DeleteLocalRef(bytes);
        if (env->ExceptionCheck())
            return false;
        if (kind == VALUE_STRING)
        {
            if (!context.addStringBytes(stringValue.size()))
                return false;
            lua_pushlstring(state, stringValue.data(), stringValue.size());
        }
        else
        {
            if (!context.addBufferBytes(stringValue.size()))
                return false;
            void* buffer = lua_newbuffer(state, stringValue.size());
            if (!stringValue.empty())
                std::memcpy(buffer, stringValue.data(), stringValue.size());
        }
        return true;
    }
    case VALUE_HOST_FUNCTION:
    {
        auto function = static_cast<jobject>(env->CallObjectMethod(value, symbols->nativeValueFunction));
        if (env->ExceptionCheck() || function == nullptr)
            return false;
        auto* instance = static_cast<NativeScriptInstance*>(lua_getthreaddata(state));
        const bool pushed = instance != nullptr && pushHostFunction(state, instance, env, function);
        env->DeleteLocalRef(function);
        if (!pushed)
            return context.fail("Host function reference could not be pushed");
        return true;
    }
    case VALUE_FUNCTION_REFERENCE:
    case VALUE_TABLE_REFERENCE:
    case VALUE_BUFFER_REFERENCE:
    {
        const jlong reference = env->CallLongMethod(value, symbols->nativeValueReference);
        if (env->ExceptionCheck())
            return false;
        auto* instance = static_cast<NativeScriptInstance*>(lua_getthreaddata(state));
        if (instance == nullptr || !instance->pushReference(state, reference))
            return context.fail("A Luau handle does not belong to this script instance");
        return true;
    }
    case VALUE_TABLE:
    {
        auto elements = static_cast<jobjectArray>(env->CallObjectMethod(value, elementsMethod));
        auto keys = static_cast<jobjectArray>(env->CallObjectMethod(value, keysMethod));
        if (env->ExceptionCheck() || elements == nullptr || keys == nullptr)
        {
            if (elements != nullptr)
                env->DeleteLocalRef(elements);
            if (keys != nullptr)
                env->DeleteLocalRef(keys);
            return false;
        }
        const jsize count = env->GetArrayLength(elements);
        if (env->GetArrayLength(keys) != count)
        {
            env->DeleteLocalRef(keys);
            env->DeleteLocalRef(elements);
            return context.fail("Native table key/value length mismatch");
        }

        // The same host value reaches the VM as the same table, so two occurrences of one host table
        // are one Luau table and rawequal holds between them.
        const jint identity = env->CallIntMethod(value, symbols->nativeValueIdentity);
        if (env->ExceptionCheck())
        {
            env->DeleteLocalRef(keys);
            env->DeleteLocalRef(elements);
            return false;
        }
        if (identity > 0 && context.pushOwner != nullptr)
        {
            const auto pushed = context.pushedTables.find(identity);
            if (pushed != context.pushedTables.end())
            {
                env->DeleteLocalRef(keys);
                env->DeleteLocalRef(elements);
                lua_getref(state, pushed->second);
                return true;
            }
        }

        lua_createtable(state, 0, count);
        const int tableIndex = lua_absindex(state, -1);
        auto* instance = static_cast<NativeScriptInstance*>(lua_getthreaddata(state));
        for (jsize index = 0; index < count; ++index)
        {
            jobject key = env->GetObjectArrayElement(keys, index);
            jobject element = env->GetObjectArrayElement(elements, index);
            if (key == nullptr || element == nullptr || !pushNativeValue(env, state, key, context, depth + 1))
            {
                if (key != nullptr)
                    env->DeleteLocalRef(key);
                if (element != nullptr)
                    env->DeleteLocalRef(element);
                env->DeleteLocalRef(keys);
                env->DeleteLocalRef(elements);
                return false;
            }
            if (!pushNativeValue(env, state, element, context, depth + 1))
            {
                env->DeleteLocalRef(key);
                env->DeleteLocalRef(element);
                env->DeleteLocalRef(keys);
                env->DeleteLocalRef(elements);
                return false;
            }
            env->DeleteLocalRef(key);
            env->DeleteLocalRef(element);
            // The entries are the table's own storage, so they are written without metamethods.
            lua_rawset(state, tableIndex);
        }
        env->DeleteLocalRef(keys);
        env->DeleteLocalRef(elements);

        if (instance == nullptr)
            return context.fail("Luau host call context is unavailable");
        auto metatable = static_cast<jobject>(env->CallObjectMethod(value, symbols->nativeValueMetatable));
        if (env->ExceptionCheck())
        {
            reportAndClearJavaException(env);
            return context.fail("Native table metatable is unavailable");
        }
        if (metatable != nullptr)
        {
            if (!pushNativeValue(env, state, metatable, context, depth + 1))
            {
                env->DeleteLocalRef(metatable);
                return false;
            }
            env->DeleteLocalRef(metatable);
            lua_setmetatable(state, tableIndex);
        }
        // A host table is remembered by where it came from, so a host call can tell it from a
        // script table, and the configured policy decides whether the script may write to it.
        instance->rememberHostTable(state, tableIndex);
        if (instance->hostTablesReadonly)
            lua_setreadonly(state, tableIndex, true);

        if (identity > 0)
        {
            if (context.pushOwner == nullptr)
                context.pushOwner = state;
            if (context.pushOwner == state)
            {
                lua_pushvalue(state, tableIndex);
                const int reference = lua_ref(state, -1);
                lua_pop(state, 1);
                if (reference > 0)
                    context.pushedTables.emplace(identity, reference);
            }
        }
        return true;
    }
    default:
        return context.fail("Unsupported Java-to-Luau value kind");
    }
}

bool NativeScriptInstance::pushGlobals(JNIEnv* env, jobjectArray globalNamesUtf8, jobjectArray globalValues)
{
    if (globalNamesUtf8 == nullptr && globalValues == nullptr)
        return true;
    if (globalNamesUtf8 == nullptr || globalValues == nullptr)
    {
        creationError = "Native global names and values must both be present";
        return false;
    }

    const jsize count = env->GetArrayLength(globalNamesUtf8);
    if (env->ExceptionCheck())
        return false;
    if (env->GetArrayLength(globalValues) != count)
    {
        creationError = "Native global name and value counts must match";
        return false;
    }

    // One transfer for the whole set, so a value two globals share is one Luau table.
    ValueCodecContext valueContext;
    for (jsize index = 0; index < count; ++index)
    {
        auto nameBytes = static_cast<jbyteArray>(env->GetObjectArrayElement(globalNamesUtf8, index));
        jobject value = env->GetObjectArrayElement(globalValues, index);
        if (env->ExceptionCheck() || nameBytes == nullptr || value == nullptr)
        {
            if (nameBytes != nullptr)
                env->DeleteLocalRef(nameBytes);
            if (value != nullptr)
                env->DeleteLocalRef(value);
            if (!env->ExceptionCheck())
                creationError = "Native global entries must not be null";
            return false;
        }

        const std::string name = getUtf8Bytes(env, nameBytes);
        env->DeleteLocalRef(nameBytes);
        const bool invalidName = name.empty() || !isValidUtf8(name) || name.find('\0') != std::string::npos;
        if (env->ExceptionCheck() || invalidName || name == "require")
        {
            env->DeleteLocalRef(value);
            if (!env->ExceptionCheck())
                creationError = name == "require" ? "Global name 'require' is reserved by the runtime"
                                                  : "Native global names must be non-empty UTF-8 without NUL";
            return false;
        }

        const bool pushed = pushNativeValue(env, globalState.get(), value, valueContext, 0);
        env->DeleteLocalRef(value);
        if (!pushed)
        {
            if (!env->ExceptionCheck())
                creationError = valueContext.error.empty() ? "Failed to push a Luau global into the VM" : valueContext.error;
            return false;
        }
        lua_setglobal(globalState.get(), name.c_str());
    }
    return true;
}

jobjectArray newNativeValueArrayFrom(JNIEnv* env, lua_State* state, int firstIndex, int resultCount, ValueCodecContext& context)
{
    const JniSymbols* symbols = jniSymbols(env);
    if (symbols == nullptr)
        return nullptr;

    jobjectArray result = env->NewObjectArray(resultCount, symbols->nativeValue, nullptr);
    if (result == nullptr)
        return nullptr;

    for (int offset = 0; offset < resultCount; ++offset)
    {
        jobject value = convertValue(env, state, firstIndex + offset, context, 0);
        if (env->ExceptionCheck() || value == nullptr)
        {
            env->DeleteLocalRef(result);
            return nullptr;
        }
        env->SetObjectArrayElement(result, offset, value);
        env->DeleteLocalRef(value);
        if (env->ExceptionCheck())
        {
            env->DeleteLocalRef(result);
            return nullptr;
        }
    }
    return result;
}

jobjectArray newNativeValueArray(JNIEnv* env, lua_State* state, int resultCount, ValueCodecContext& context)
{
    return newNativeValueArrayFrom(env, state, 1, resultCount, context);
}

/** Builds the result of one function handle invocation, as the Java side reads it. */
jobject newNativeHostCallResult(JNIEnv* env, int status, jobjectArray values, std::string_view message, jobject errorValue = nullptr)
{
    const JniSymbols* symbols = jniSymbols(env);
    if (symbols == nullptr)
        return nullptr;
    jbyteArray messageBytes = message.empty() ? nullptr : newByteArray(env, message);
    if (messageBytes == nullptr && !message.empty())
        return nullptr;
    jobject result = env->NewObject(
        symbols->hostCallResult,
        symbols->hostCallResultConstructor,
        static_cast<jint>(status),
        values,
        messageBytes,
        static_cast<jlong>(0),
        errorValue
    );
    if (messageBytes != nullptr)
        env->DeleteLocalRef(messageBytes);
    return result;
}

void reportAndClearJavaException(JNIEnv* env)
{
    if (env->ExceptionCheck())
    {
        env->ExceptionDescribe();
        env->ExceptionClear();
    }
}

bool pushHostModule(lua_State* state, NativeScriptInstance* instance, std::string_view moduleName)
{
    JNIEnv* env = instance->environment();
    if (env == nullptr)
        luaL_error(state, "%s", "Java host environment is unavailable");

    const JniSymbols* symbols = jniSymbols(env);
    jmethodID exportsMethod = symbols == nullptr ? nullptr : symbols->hostRegistryExports;
    jbyteArray moduleNameBytes = exportsMethod == nullptr ? nullptr : newByteArray(env, moduleName);
    jobject exports = moduleNameBytes == nullptr ? nullptr : env->CallObjectMethod(instance->hostRegistry, exportsMethod, moduleNameBytes);
    if (moduleNameBytes != nullptr)
        env->DeleteLocalRef(moduleNameBytes);
    if (env->ExceptionCheck())
    {
        reportAndClearJavaException(env);
        luaL_error(state, "%s", "Host module lookup failed internally");
    }
    if (exports == nullptr)
        return false;

    ValueCodecContext context;
    const bool pushed = pushNativeValue(env, state, exports, context, 0);
    env->DeleteLocalRef(exports);
    if (env->ExceptionCheck())
    {
        reportAndClearJavaException(env);
        luaL_error(state, "%s", "Host module table could not be pushed internally");
    }
    if (!pushed)
        luaL_error(state, "%s", context.error.empty() ? "Host module table could not be pushed" : context.error.c_str());
    return true;
}

bool applyLibraryExtensions(
    NativeScriptInstance& instance,
    JNIEnv* env,
    jobjectArray libraryNamesUtf8,
    jobjectArray memberNamesUtf8,
    jobjectArray values
)
{
    if (libraryNamesUtf8 == nullptr && memberNamesUtf8 == nullptr && values == nullptr)
        return true;
    if (libraryNamesUtf8 == nullptr || memberNamesUtf8 == nullptr || values == nullptr)
    {
        instance.creationError = "Native library extension arrays must all be present";
        return false;
    }
    const jsize count = env->GetArrayLength(libraryNamesUtf8);
    if (env->ExceptionCheck())
        return false;
    if (env->GetArrayLength(memberNamesUtf8) != count || env->GetArrayLength(values) != count)
    {
        instance.creationError = "Native library extension array lengths must match";
        return false;
    }

    for (jsize index = 0; index < count; ++index)
    {
        auto libraryBytes = static_cast<jbyteArray>(env->GetObjectArrayElement(libraryNamesUtf8, index));
        auto memberBytes = static_cast<jbyteArray>(env->GetObjectArrayElement(memberNamesUtf8, index));
        jobject value = env->GetObjectArrayElement(values, index);
        if (env->ExceptionCheck() || libraryBytes == nullptr || memberBytes == nullptr || value == nullptr)
        {
            if (libraryBytes != nullptr)
                env->DeleteLocalRef(libraryBytes);
            if (memberBytes != nullptr)
                env->DeleteLocalRef(memberBytes);
            if (value != nullptr)
                env->DeleteLocalRef(value);
            if (!env->ExceptionCheck())
                instance.creationError = "Native library extension entries must not be null";
            return false;
        }

        const std::string libraryName = getUtf8Bytes(env, libraryBytes);
        const std::string memberName = getUtf8Bytes(env, memberBytes);
        env->DeleteLocalRef(libraryBytes);
        env->DeleteLocalRef(memberBytes);
        if (env->ExceptionCheck())
        {
            env->DeleteLocalRef(value);
            return false;
        }

        lua_getglobal(instance.globalState.get(), libraryName.c_str());
        if (!lua_istable(instance.globalState.get(), -1))
        {
            lua_pop(instance.globalState.get(), 1);
            env->DeleteLocalRef(value);
            instance.creationError = "Native library extension targets a closed library: " + libraryName;
            return false;
        }
        const int libraryIndex = lua_absindex(instance.globalState.get(), -1);
        ValueCodecContext valueContext;
        const bool pushed = pushNativeValue(env, instance.globalState.get(), value, valueContext, 0);
        env->DeleteLocalRef(value);
        if (!pushed)
        {
            lua_pop(instance.globalState.get(), 1);
            if (!env->ExceptionCheck())
                instance.creationError = valueContext.error.empty() ? "Failed to push a library extension" : valueContext.error;
            return false;
        }
        const int delta = lua_gettop(instance.globalState.get()) - libraryIndex;
        if (delta != 1)
        {
            instance.creationError = "Native library extension push left " + std::to_string(delta) + " values";
            lua_pop(instance.globalState.get(), delta);
            return false;
        }
        lua_setfield(instance.globalState.get(), libraryIndex, memberName.c_str());
        lua_pop(instance.globalState.get(), 1);
    }
    return true;
}

int invokeHostFunction(lua_State* state)
{
    auto* instance = static_cast<NativeScriptInstance*>(lua_getthreaddata(state));
    if (instance == nullptr)
        luaL_error(state, "%s", "Luau host call context is unavailable");
    JNIEnv* env = instance->environment();
    if (env == nullptr || instance->currentHostContext == nullptr)
        luaL_error(state, "%s", "Java host call context is unavailable");

    ExecutionContext& execution = instance->context;
    ++execution.hostCalls;
    if (execution.hostCalls > execution.maxHostCalls)
    {
        execution.exceededLimit = EXECUTION_HOST_CALL_LIMIT;
        luaL_error(state, "%s", "Luau execution exceeded its host-call budget");
    }

    const auto* handle = static_cast<const HostFunctionHandle*>(lua_tolightuserdata(state, lua_upvalueindex(1)));
    if (handle == nullptr || handle->function == nullptr)
        luaL_error(state, "%s", "Luau host function handle is unavailable");

    ValueCodecContext argumentContext;
    // A table the host pushed reaches it again as the data it holds.
    argumentContext.hostArguments = true;
    const JniSymbols* const callSymbols = jniSymbols(env);
    if (callSymbols != nullptr && callSymbols->hostFunctionKeepsTableReferences != nullptr &&
        env->CallBooleanMethod(handle->function, callSymbols->hostFunctionKeepsTableReferences) == JNI_TRUE)
        argumentContext.forceTableReferences = true;
    jobjectArray arguments = newNativeValueArray(env, state, lua_gettop(state), argumentContext);
    if (arguments == nullptr)
    {
        if (env->ExceptionCheck())
        {
            reportAndClearJavaException(env);
            luaL_error(state, "%s", "Host argument conversion failed internally");
        }
        execution.exceededLimit = argumentContext.limitExceeded ? EXECUTION_VALUE_LIMIT : EXECUTION_VALUE_ERROR;
        luaL_error(state, "%s", argumentContext.error.empty() ? "Failed to encode host function arguments" : argumentContext.error.c_str());
    }

    const JniSymbols* symbols = jniSymbols(env);
    jmethodID invokeMethod = symbols == nullptr ? nullptr : symbols->hostRegistryInvoke;
    // A host function is the only place a host can call back into the VM, so the state it runs on is
    // remembered for the duration of the call.
    lua_State* previousCallState = instance->activeCallState;
    instance->activeCallState = state;
    jobject callResult = invokeMethod == nullptr
                             ? nullptr
                             : env->CallObjectMethod(instance->hostRegistry, invokeMethod, handle->function, arguments, instance->currentHostContext);
    instance->activeCallState = previousCallState;
    env->DeleteLocalRef(arguments);
    if (env->ExceptionCheck() || callResult == nullptr)
    {
        if (callResult != nullptr)
            env->DeleteLocalRef(callResult);
        reportAndClearJavaException(env);
        luaL_error(state, "%s", "Host function failed internally");
    }

    jmethodID statusMethod = symbols == nullptr ? nullptr : symbols->hostCallResultStatus;
    jmethodID valuesMethod = symbols == nullptr ? nullptr : symbols->hostCallResultValues;
    jmethodID messageMethod = symbols == nullptr ? nullptr : symbols->hostCallResultMessage;
    jmethodID outputMethod = symbols == nullptr ? nullptr : symbols->hostCallResultOutput;
    jmethodID errorValueMethod = symbols == nullptr ? nullptr : symbols->hostCallResultErrorValue;
    if (statusMethod == nullptr || valuesMethod == nullptr || messageMethod == nullptr || outputMethod == nullptr || errorValueMethod == nullptr)
    {
        env->DeleteLocalRef(callResult);
        reportAndClearJavaException(env);
        luaL_error(state, "%s", "Host function result binding failed internally");
    }

    const jint status = env->CallIntMethod(callResult, statusMethod);
    if (env->ExceptionCheck())
    {
        env->DeleteLocalRef(callResult);
        reportAndClearJavaException(env);
        luaL_error(state, "%s", "Host function returned an invalid boundary result");
    }
    const jlong outputBytes = env->CallLongMethod(callResult, outputMethod);
    if (env->ExceptionCheck() || outputBytes < 0)
    {
        env->DeleteLocalRef(callResult);
        reportAndClearJavaException(env);
        luaL_error(state, "%s", "Host function returned an invalid boundary result");
    }
    auto messageBytes = static_cast<jbyteArray>(env->CallObjectMethod(callResult, messageMethod));
    if (env->ExceptionCheck())
    {
        env->DeleteLocalRef(callResult);
        reportAndClearJavaException(env);
        luaL_error(state, "%s", "Host function returned an invalid boundary result");
    }
    auto values = static_cast<jobjectArray>(env->CallObjectMethod(callResult, valuesMethod));
    if (env->ExceptionCheck() || values == nullptr)
    {
        if (messageBytes != nullptr)
            env->DeleteLocalRef(messageBytes);
        env->DeleteLocalRef(callResult);
        reportAndClearJavaException(env);
        luaL_error(state, "%s", "Host function returned an invalid boundary result");
    }

    const uint64_t output = static_cast<uint64_t>(outputBytes);
    if (output > execution.maxHostOutputBytes - std::min(execution.hostOutputBytes, execution.maxHostOutputBytes))
    {
        env->DeleteLocalRef(values);
        if (messageBytes != nullptr)
            env->DeleteLocalRef(messageBytes);
        env->DeleteLocalRef(callResult);
        execution.hostOutputBytes = output > std::numeric_limits<uint64_t>::max() - execution.hostOutputBytes ? std::numeric_limits<uint64_t>::max()
                                                                                                              : execution.hostOutputBytes + output;
        execution.exceededLimit = EXECUTION_HOST_OUTPUT_LIMIT;
        luaL_error(state, "%s", "Luau execution exceeded its host-output budget");
    }
    execution.hostOutputBytes += output;

    if (status != 0)
    {
        const std::string message = messageBytes == nullptr ? "Host function failed" : getUtf8Bytes(env, messageBytes);
        env->DeleteLocalRef(values);
        if (messageBytes != nullptr)
            env->DeleteLocalRef(messageBytes);
        if (env->ExceptionCheck())
        {
            env->DeleteLocalRef(callResult);
            reportAndClearJavaException(env);
            luaL_error(state, "%s", "Host function error conversion failed internally");
        }
        if (status == 3)
            execution.exceededLimit = EXECUTION_VALUE_LIMIT;

        // A declared failure may carry the error object itself. It reaches the script as the value
        // the host raised, the way lua_error raises one, so it gets no location prefix.
        auto errorValue = static_cast<jobject>(env->CallObjectMethod(callResult, errorValueMethod));
        env->DeleteLocalRef(callResult);
        if (env->ExceptionCheck())
        {
            reportAndClearJavaException(env);
            luaL_error(state, "%s", "Host function error conversion failed internally");
        }
        if (errorValue == nullptr)
            luaL_error(state, "%s", message.c_str());

        ValueCodecContext errorContext;
        const bool pushed = pushNativeValue(env, state, errorValue, errorContext, 0);
        env->DeleteLocalRef(errorValue);
        if (pushed)
            lua_error(state);
        if (env->ExceptionCheck())
        {
            reportAndClearJavaException(env);
            luaL_error(state, "%s", "Host function error conversion failed internally");
        }
        luaL_error(state, "%s", message.c_str());
    }

    if (messageBytes != nullptr)
        env->DeleteLocalRef(messageBytes);
    const jsize resultCount = env->GetArrayLength(values);
    ValueCodecContext resultContext;
    for (jsize index = 0; index < resultCount; ++index)
    {
        jobject value = env->GetObjectArrayElement(values, index);
        if (value == nullptr || !pushNativeValue(env, state, value, resultContext, 0))
        {
            if (value != nullptr)
                env->DeleteLocalRef(value);
            env->DeleteLocalRef(values);
            env->DeleteLocalRef(callResult);
            if (env->ExceptionCheck())
            {
                reportAndClearJavaException(env);
                luaL_error(state, "%s", "Host return conversion failed internally");
            }
            execution.exceededLimit = resultContext.limitExceeded ? EXECUTION_VALUE_LIMIT : EXECUTION_VALUE_ERROR;
            luaL_error(state, "%s", resultContext.error.empty() ? "Failed to decode host function return values" : resultContext.error.c_str());
        }
        env->DeleteLocalRef(value);
    }
    env->DeleteLocalRef(values);
    env->DeleteLocalRef(callResult);
    return resultCount;
}

jobject newNativeStackFrame(JNIEnv* env, const DebugStackFrame& frame)
{
    const JniSymbols* symbols = jniSymbols(env);
    if (symbols == nullptr)
        return nullptr;

    jbyteArray moduleName = newByteArray(env, frame.moduleName);
    jbyteArray functionName = newByteArray(env, frame.functionName);
    if (moduleName == nullptr || functionName == nullptr)
    {
        if (moduleName != nullptr)
            env->DeleteLocalRef(moduleName);
        if (functionName != nullptr)
            env->DeleteLocalRef(functionName);
        return nullptr;
    }
    jobject result = env->NewObject(symbols->stackFrame, symbols->stackFrameConstructor, moduleName, functionName, static_cast<jint>(frame.line));
    env->DeleteLocalRef(moduleName);
    env->DeleteLocalRef(functionName);
    return result;
}

jobject newNativePauseInfo(JNIEnv* env, const PauseSnapshot& pause)
{
    const JniSymbols* symbols = jniSymbols(env);
    if (symbols == nullptr)
        return nullptr;
    jobjectArray frames = env->NewObjectArray(static_cast<jsize>(pause.stackFrames.size()), symbols->stackFrame, nullptr);
    if (frames == nullptr)
        return nullptr;

    for (size_t index = 0; index < pause.stackFrames.size(); ++index)
    {
        jobject frame = newNativeStackFrame(env, pause.stackFrames[index]);
        if (frame == nullptr)
        {
            env->DeleteLocalRef(frames);
            return nullptr;
        }
        env->SetObjectArrayElement(frames, static_cast<jsize>(index), frame);
        env->DeleteLocalRef(frame);
        if (env->ExceptionCheck())
        {
            env->DeleteLocalRef(frames);
            return nullptr;
        }
    }

    jbyteArray moduleName = newByteArray(env, pause.moduleName);
    if (moduleName == nullptr)
    {
        env->DeleteLocalRef(frames);
        return nullptr;
    }

    jobject result = env->NewObject(
        symbols->pauseInfo,
        symbols->pauseInfoConstructor,
        static_cast<jint>(pause.reason),
        moduleName,
        static_cast<jint>(pause.line),
        static_cast<jint>(pause.stackDepth),
        frames
    );
    env->DeleteLocalRef(moduleName);
    env->DeleteLocalRef(frames);
    return result;
}

/** Builds an error value from either the decoded value or the Luau type name it degrades to. */
jobject newNativeErrorValue(JNIEnv* env, jobject value, jbyteArray typeName)
{
    const JniSymbols* symbols = jniSymbols(env);
    if (symbols == nullptr)
        return nullptr;
    return env->NewObject(symbols->errorValue, symbols->errorValueConstructor, value, typeName);
}

/**
 * Reads the error object Luau left at the top of the thread stack.
 *
 * The object is decoded with the value encoder, so an error that can cross the value boundary
 * arrives as the value itself; one that cannot keeps only its Luau type name. The stack is left
 * as it was, and no script code runs here: the error object is never converted to text through
 * __tostring.
 */
jobject decodeErrorValue(JNIEnv* env, lua_State* thread, bool allowReferences)
{
    ValueCodecContext context;
    // An error value crosses the boundary the way any other value does: a table that carries a
    // metatable and a closure arrive as the handle the VM holds, so the host receives the very
    // value the script raised. A one-shot execution hands out no handle that could outlive it, and a
    // debug hook reports a snapshot rather than a value the host may keep, so both take the type
    // name instead.
    context.allowReferences = allowReferences;
    jobject value = convertValue(env, thread, -1, context, 0);
    if (value != nullptr)
    {
        jobject result = newNativeErrorValue(env, value, nullptr);
        env->DeleteLocalRef(value);
        return result;
    }
    if (env->ExceptionCheck())
        return nullptr;

    const std::string typeName(lua_typename(thread, lua_type(thread, -1)));
    jbyteArray typeNameBytes = newByteArray(env, typeName);
    if (typeNameBytes == nullptr)
        return nullptr;
    jobject result = newNativeErrorValue(env, nullptr, typeNameBytes);
    env->DeleteLocalRef(typeNameBytes);
    return result;
}

jobject newNativeExecutionResult(
    JNIEnv* env,
    int status,
    jobjectArray values,
    std::string_view message,
    uint64_t elapsedNanos,
    const ExecutionContext& context,
    const PauseSnapshot* pause = nullptr,
    jobject errorValue = nullptr
)
{
    const JniSymbols* symbols = jniSymbols(env);
    if (symbols == nullptr)
        return nullptr;

    const std::string boundedMessage = boundedErrorMessage(message);
    jbyteArray messageBytes = boundedMessage.empty() ? nullptr : newByteArray(env, boundedMessage);
    if (!boundedMessage.empty() && messageBytes == nullptr)
        return nullptr;
    jobject pauseInfo = pause == nullptr ? nullptr : newNativePauseInfo(env, *pause);
    if (pause != nullptr && pauseInfo == nullptr)
    {
        if (messageBytes != nullptr)
            env->DeleteLocalRef(messageBytes);
        return nullptr;
    }

    jobject result = env->NewObject(
        symbols->executionResult,
        symbols->executionResultConstructor,
        static_cast<jint>(status),
        values,
        messageBytes,
        static_cast<jlong>(elapsedNanos),
        static_cast<jlong>(context.interruptChecks),
        static_cast<jlong>(context.currentMemory),
        static_cast<jlong>(context.peakMemory),
        static_cast<jlong>(context.hostCalls),
        static_cast<jlong>(context.hostOutputBytes),
        pauseInfo,
        errorValue
    );
    if (messageBytes != nullptr)
        env->DeleteLocalRef(messageBytes);
    if (pauseInfo != nullptr)
        env->DeleteLocalRef(pauseInfo);
    return result;
}

void prepareExecution(
    ExecutionContext& context,
    uint64_t maxRuntimeNanos,
    uint64_t maxInterruptChecks,
    uint64_t maxHostCalls,
    uint64_t maxHostOutputBytes
)
{
    context.interruptChecks = 0;
    context.maxInterruptChecks = maxInterruptChecks;
    context.hostCalls = 0;
    context.maxHostCalls = maxHostCalls;
    context.hostOutputBytes = 0;
    context.maxHostOutputBytes = maxHostOutputBytes;
    // The peak belongs to the invocation, not to the VM's lifetime: an invocation starts at the
    // level the last one left, and its peak is the highest level it reached from there.
    context.peakMemory = context.currentMemory;
    context.elapsedNanos = 0;
    context.maxRuntimeNanos = maxRuntimeNanos;
    context.exceededLimit = EXECUTION_COMPLETED;
    context.lastStatus = EXECUTION_COMPLETED;
    context.pauseRequested.store(false);
    context.terminateRequested.store(false);
    context.hostInterruptPending = false;
}

void startExecutionSegment(lua_State* thread, ExecutionContext& context)
{
    // The interrupt is installed for the span of one execution segment, because the deadline it
    // reads belongs to that segment: a safepoint outside a segment must not see the last one.
    lua_callbacks(thread)->interrupt = executionInterrupt;
    context.startedAt = std::chrono::steady_clock::now();
    const uint64_t remaining = context.elapsedNanos >= context.maxRuntimeNanos ? 0 : context.maxRuntimeNanos - context.elapsedNanos;
    context.deadline = context.startedAt + std::chrono::nanoseconds(static_cast<int64_t>(remaining));
}

void finishExecutionSegment(lua_State* thread, ExecutionContext& context)
{
    // Uninstalling before anything else runs code again keeps the next segment's deadline out of the
    // way: lua_resetthread closes upvalues, which can run script code, and it runs between segments.
    lua_callbacks(thread)->interrupt = nullptr;
    const auto finishedAt = std::chrono::steady_clock::now();
    const uint64_t segmentNanos = static_cast<uint64_t>(std::chrono::duration_cast<std::chrono::nanoseconds>(finishedAt - context.startedAt).count());
    context.elapsedNanos = segmentNanos > std::numeric_limits<uint64_t>::max() - context.elapsedNanos ? std::numeric_limits<uint64_t>::max()
                                                                                                      : context.elapsedNanos + segmentNanos;
    if (context.elapsedNanos >= context.maxRuntimeNanos && context.exceededLimit == EXECUTION_COMPLETED)
        context.exceededLimit = EXECUTION_RUNTIME_LIMIT;
}

/**
 * The message for an invocation the runtime ended itself.
 *
 * <p>Only the outcomes the runtime produces by breaking the resume have no error object: a spent
 * runtime or safepoint budget and a debugger termination. Every other failure carries the value
 * Luau raised, and its text is read from that value instead.
 */
std::string executionFailureMessage(int status)
{
    if (status == EXECUTION_RUNTIME_LIMIT)
        return "Luau execution exceeded its maximum runtime";
    if (status == EXECUTION_INTERRUPT_LIMIT)
        return "Luau execution exceeded its interrupt-check budget";
    if (status == EXECUTION_TERMINATED)
        return "Luau execution was terminated by a debugger request";
    return "Luau execution failed";
}

/** Whether the invocation is currently suspended by a script yield across the host boundary. */
bool yieldSuspended(const NativeScriptInstance& instance)
{
    return !instance.paused && instance.activeOperation != ActiveOperation::None && instance.thread != nullptr &&
           lua_status(instance.thread) == LUA_YIELD;
}

/** Whether the instance holds a suspended invocation that another call must not disturb. */
bool invocationSuspended(const NativeScriptInstance& instance)
{
    return instance.paused || yieldSuspended(instance);
}

/** Whether an execution status leaves the invocation resumable instead of settling it. */
bool executionSuspended(int status)
{
    return status == EXECUTION_PAUSED || status == EXECUTION_YIELDED;
}

jobject finishExecution(JNIEnv* env, NativeScriptInstance& instance, int executionStatus, int exportIndex, bool retainResults)
{
    ExecutionContext& context = instance.context;
    lua_State* thread = instance.thread;
    if (executionStatus == LUA_BREAK && context.exceededLimit == EXECUTION_COMPLETED)
    {
        // LUA_BREAK is one upstream outcome: the resume stopped at a break. Why it stopped is the
        // pause snapshot's reason, which a breakpoint, a step, a requested pause and a host callback
        // interrupt all record, so the host learns the distinction from the pause it resumes.
        context.lastStatus = EXECUTION_PAUSED;
        if (!instance.pauseSnapshot.has_value())
        {
            // Every lua_break the interpreter obeys is preceded by a snapshot; a break without one
            // means the native boundary is in a state it cannot describe, not a Luau outcome.
            context.lastStatus = EXECUTION_RUNTIME_FAILED;
            jobject result =
                newNativeExecutionResult(env, EXECUTION_RUNTIME_FAILED, nullptr, "Luau paused without debugger state", context.elapsedNanos, context);
            settleFailedExecution(instance);
            return result;
        }
        return newNativeExecutionResult(env, EXECUTION_PAUSED, nullptr, {}, context.elapsedNanos, context, &*instance.pauseSnapshot);
    }

    instance.releaseDebugFunctions();
    instance.paused = false;
    instance.pauseSnapshot.reset();
    instance.pausedThreads.clear();
    lua_singlestep(thread, false);
    clearSingleStep(instance);
    if (executionStatus == LUA_YIELD && context.exceededLimit == EXECUTION_COMPLETED)
    {
        // The thread stays suspended with the yielded values on its stack; resuming replaces them
        // with the values the host supplies.
        ValueCodecContext valueContext;
        valueContext.allowReferences = instance.allowReferences;
        jobjectArray values = newNativeValueArray(env, thread, lua_gettop(thread), valueContext);
        if (values == nullptr)
        {
            if (env->ExceptionCheck())
                return nullptr;
            context.lastStatus = valueContext.limitExceeded ? EXECUTION_VALUE_LIMIT : EXECUTION_VALUE_ERROR;
            jobject result = newNativeExecutionResult(
                env,
                context.lastStatus,
                nullptr,
                valueContext.error.empty() ? "Failed to encode yielded Luau values" : valueContext.error,
                context.elapsedNanos,
                context
            );
            settleFailedExecution(instance);
            return result;
        }
        context.lastStatus = EXECUTION_YIELDED;
        jobject result = newNativeExecutionResult(env, EXECUTION_YIELDED, values, {}, context.elapsedNanos, context);
        env->DeleteLocalRef(values);
        return result;
    }
    if (executionStatus != LUA_OK || context.exceededLimit != EXECUTION_COMPLETED)
    {
        const int status = context.exceededLimit != EXECUTION_COMPLETED ? context.exceededLimit : EXECUTION_RUNTIME_FAILED;
        context.lastStatus = status;
        // Luau leaves the value it raised at the top of the thread stack for every error status; a
        // yield, a break and a resume that settled normally leave no error object there. A reached
        // limit travels as an ordinary Luau error when the runtime raised it with luaL_error (the
        // host-call, output and value-codec budgets) and as a break when it had to stop the resume
        // itself (the runtime and safepoint budgets, a debugger termination).
        const bool raisedValue = executionStatus != LUA_OK && executionStatus != LUA_YIELD && executionStatus != LUA_BREAK;
        jobject errorValue = raisedValue ? decodeErrorValue(env, thread, instance.allowReferences) : nullptr;
        if (errorValue == nullptr && env->ExceptionCheck())
            return nullptr;
        const std::string message = raisedValue ? luaError(thread) : executionFailureMessage(status);
        jobject result = newNativeExecutionResult(env, status, nullptr, message, context.elapsedNanos, context, nullptr, errorValue);
        if (errorValue != nullptr)
            env->DeleteLocalRef(errorValue);
        settleFailedExecution(instance);
        return result;
    }

    // Upstream leaves every returned value on the stack; the host adopts one of them as the export
    // table and receives the others as data.
    if (retainResults)
        instance.retainLastResult(thread);
    if (exportIndex >= 1 && exportIndex <= lua_gettop(thread) && lua_type(thread, exportIndex) == LUA_TTABLE)
    {
        instance.adoptExports(thread, exportIndex);
        lua_remove(thread, exportIndex);
    }

    ValueCodecContext valueContext;
    valueContext.allowReferences = instance.allowReferences;
    jobjectArray values = newNativeValueArray(env, thread, lua_gettop(thread), valueContext);
    if (values == nullptr)
    {
        if (env->ExceptionCheck())
            return nullptr;
        context.lastStatus = valueContext.limitExceeded ? EXECUTION_VALUE_LIMIT : EXECUTION_VALUE_ERROR;
        jobject result = newNativeExecutionResult(
            env,
            context.lastStatus,
            nullptr,
            valueContext.error.empty() ? "Failed to encode Luau return values" : valueContext.error,
            context.elapsedNanos,
            context
        );
        settleFailedExecution(instance);
        return result;
    }
    if (env->ExceptionCheck())
        return nullptr;
    context.lastStatus = EXECUTION_COMPLETED;
    jobject result = newNativeExecutionResult(env, EXECUTION_COMPLETED, values, {}, context.elapsedNanos, context);
    env->DeleteLocalRef(values);
    return result;
}

/**
 * Continues the paused resume chain, innermost coroutine first.
 *
 * With `raiseError` the innermost coroutine is resumed through `lua_resumeerror` instead, so the
 * value already on top of its stack travels through the program's own error handling.
 */
int resumePausedThreadChain(NativeScriptInstance& instance, bool raiseError)
{
    const std::vector<lua_State*> suspendedThreads = std::move(instance.pausedThreads);
    instance.pausedThreads.clear();

    int executionStatus = LUA_BREAK;
    for (size_t index = 0; index < suspendedThreads.size(); ++index)
    {
        lua_State* state = suspendedThreads[index];
        size_t dormantDepth = 0;
        for (size_t parentIndex = index + 1; parentIndex < suspendedThreads.size(); ++parentIndex)
            dormantDepth += debugStackDepth(suspendedThreads[parentIndex]);
        instance.stepActiveThread = state;
        instance.stepDormantDepth = dormantDepth;
        const bool singleStep =
            instance.stepMode != StepMode::None || instance.debugState.singleStepThreads.find(state) != instance.debugState.singleStepThreads.end();
        lua_singlestep(state, singleStep);
        // Raising an error happens in the coroutine that stopped; the parents above it continue the
        // way the resume chain reports a coroutine that failed.
        executionStatus = raiseError && index == 0 ? lua_resumeerror(state, nullptr) : lua_resume(state, nullptr, 0);
        if (executionStatus != LUA_BREAK)
            continue;

        lua_State* child = state;
        for (size_t parentIndex = index + 1; parentIndex < suspendedThreads.size(); ++parentIndex)
        {
            lua_State* parent = suspendedThreads[parentIndex];
            appendPausedParent(instance, child, parent);
            child = parent;
        }
        return executionStatus;
    }
    return executionStatus;
}

jobject terminatePausedExecution(JNIEnv* env, NativeScriptInstance& instance, std::string_view message)
{
    lua_resetthread(instance.thread);
    instance.loadingModules.clear();
    instance.pauseSnapshot.reset();
    instance.pausedThreads.clear();
    instance.releaseDebugFunctions();
    instance.paused = false;
    instance.skipBreakpointOnce = false;
    instance.activeOperation = ActiveOperation::None;
    instance.currentHostContext = nullptr;
    instance.clearLastResult();
    clearSingleStep(instance);
    instance.context.pauseRequested.store(false);
    instance.context.terminateRequested.store(false);
    instance.context.lastStatus = EXECUTION_TERMINATED;
    return newNativeExecutionResult(env, EXECUTION_TERMINATED, nullptr, message, instance.context.elapsedNanos, instance.context);
}

jobject executeChunk(
    JNIEnv* env,
    NativeScriptInstance& instance,
    const std::string& chunk,
    const std::string& bytecode,
    uint64_t maxRuntimeNanos,
    uint64_t maxInterruptChecks,
    uint64_t maxHostCalls,
    uint64_t maxHostOutputBytes,
    int exportIndex = -1
)
{
    ExecutionContext& context = instance.context;
    lua_State* thread = instance.thread;
    instance.clearLastResult();
    prepareExecution(context, maxRuntimeNanos, maxInterruptChecks, maxHostCalls, maxHostOutputBytes);

    const int loadStatus = luau_load(thread, chunk.c_str(), bytecode.data(), bytecode.size(), 0);
    if (loadStatus != LUA_OK)
    {
        // A bare LUA_ERRMEM is an upstream error status even though its value is the fixed
        // "not enough memory" string; the VM memory limit is only the outcome when this runtime's
        // own allocator refused the block.
        const bool limited = context.exceededLimit == EXECUTION_MEMORY_LIMIT;
        context.lastStatus = limited ? EXECUTION_MEMORY_LIMIT : EXECUTION_RUNTIME_FAILED;
        jobject errorValue = decodeErrorValue(env, thread, instance.allowReferences);
        if (errorValue == nullptr && env->ExceptionCheck())
            return nullptr;
        jobject result =
            newNativeExecutionResult(env, context.lastStatus, nullptr, luaError(thread), context.elapsedNanos, context, nullptr, errorValue);
        if (errorValue != nullptr)
            env->DeleteLocalRef(errorValue);
        settleFailedExecution(instance);
        return result;
    }
    rememberModuleClosure(instance, thread, chunk, -1);

    startExecutionSegment(thread, context);
    const int executionStatus = lua_resume(thread, nullptr, 0);
    finishExecutionSegment(thread, context);
    return finishExecution(env, instance, executionStatus, exportIndex, true);
}
/** Stages a diagnostic can carry; the Java enum mirrors these ids. */
constexpr int DIAGNOSTIC_PARSE = 0;
constexpr int DIAGNOSTIC_TYPE = 1;
constexpr int DIAGNOSTIC_LINT = 2;
constexpr int DIAGNOSTIC_COMPILE = 3;
constexpr int DIAGNOSTIC_TIMEOUT = 4;

/** Severities a diagnostic can carry; the Java enum mirrors these ids. */
constexpr int DIAGNOSTIC_ERROR = 0;
constexpr int DIAGNOSTIC_WARNING = 1;

struct CompilationDiagnosticData
{
    int stage = DIAGNOSTIC_TYPE;
    int severity = DIAGNOSTIC_ERROR;
    // The upstream identifier: the error name the analyzer reports, or the lint warning name. Empty
    // when the stage has no upstream name of its own.
    std::optional<std::string> code;
    std::string moduleName;
    std::string message;
    int startLine = 0;
    int startColumn = 0;
    int endLine = 0;
    int endColumn = 0;
};

jobjectArray newCompilationDiagnosticArray(JNIEnv* env, const std::vector<CompilationDiagnosticData>& diagnostics)
{
    const JniSymbols* symbols = jniSymbols(env);
    if (symbols == nullptr)
        return nullptr;

    jobjectArray result = env->NewObjectArray(static_cast<jsize>(diagnostics.size()), symbols->compilationDiagnostic, nullptr);
    if (result == nullptr)
        return nullptr;

    for (size_t index = 0; index < diagnostics.size(); ++index)
    {
        jbyteArray code = diagnostics[index].code ? newByteArray(env, *diagnostics[index].code) : nullptr;
        jbyteArray moduleName = newByteArray(env, diagnostics[index].moduleName);
        jbyteArray message = newByteArray(env, diagnostics[index].message);
        if (moduleName == nullptr || message == nullptr)
        {
            if (code != nullptr)
                env->DeleteLocalRef(code);
            if (moduleName != nullptr)
                env->DeleteLocalRef(moduleName);
            if (message != nullptr)
                env->DeleteLocalRef(message);
            env->DeleteLocalRef(result);
            return nullptr;
        }
        jobject diagnostic = env->NewObject(
            symbols->compilationDiagnostic,
            symbols->compilationDiagnosticConstructor,
            static_cast<jint>(diagnostics[index].stage),
            static_cast<jint>(diagnostics[index].severity),
            code,
            moduleName,
            message,
            static_cast<jint>(diagnostics[index].startLine),
            static_cast<jint>(diagnostics[index].startColumn),
            static_cast<jint>(diagnostics[index].endLine),
            static_cast<jint>(diagnostics[index].endColumn)
        );
        if (code != nullptr)
            env->DeleteLocalRef(code);
        env->DeleteLocalRef(moduleName);
        env->DeleteLocalRef(message);
        if (diagnostic == nullptr)
        {
            env->DeleteLocalRef(result);
            return nullptr;
        }
        env->SetObjectArrayElement(result, static_cast<jsize>(index), diagnostic);
        env->DeleteLocalRef(diagnostic);
        if (env->ExceptionCheck())
        {
            env->DeleteLocalRef(result);
            return nullptr;
        }
    }
    return result;
}

/**
 * Wraps one compilation outcome. The bytecode and the error text the compiler wrote exclude each
 * other, so a source the compiler rejects travels back as data and only a broken native boundary
 * throws.
 */
jobject newCompilationResult(JNIEnv* env, jbyteArray bytecode, jbyteArray errorText)
{
    const JniSymbols* symbols = jniSymbols(env);
    if (symbols == nullptr)
    {
        if (bytecode != nullptr)
            env->DeleteLocalRef(bytecode);
        if (errorText != nullptr)
            env->DeleteLocalRef(errorText);
        return nullptr;
    }
    jobject result = env->NewObject(symbols->compilationResult, symbols->compilationResultConstructor, bytecode, errorText);
    if (bytecode != nullptr)
        env->DeleteLocalRef(bytecode);
    if (errorText != nullptr)
        env->DeleteLocalRef(errorText);
    return result;
}

/** Builds a diagnostic from an upstream location, which is zero-based and right-open. */
CompilationDiagnosticData locationDiagnostic(
    int stage,
    int severity,
    const char* code,
    std::string moduleName,
    std::string message,
    const Luau::Location& location
)
{
    CompilationDiagnosticData diagnostic;
    diagnostic.stage = stage;
    diagnostic.severity = severity;
    if (code != nullptr)
        diagnostic.code = code;
    diagnostic.moduleName = std::move(moduleName);
    diagnostic.message = std::move(message);
    diagnostic.startLine = static_cast<int>(location.begin.line + 1);
    diagnostic.startColumn = static_cast<int>(location.begin.column + 1);
    diagnostic.endLine = static_cast<int>(location.end.line + 1);
    diagnostic.endColumn = static_cast<int>(location.end.column + 1);
    return diagnostic;
}

/** Builds a diagnostic from one lint warning; its name is the upstream code of that warning. */
CompilationDiagnosticData lintDiagnostic(int severity, std::string moduleName, const Luau::LintWarning& warning)
{
    return locationDiagnostic(
        DIAGNOSTIC_LINT, severity, Luau::LintWarning::getName(warning.code), std::move(moduleName), warning.text, warning.location
    );
}

/** Appends a diagnostic unless the same one was already reported while checking another module. */
void addCompilationDiagnostic(
    std::vector<CompilationDiagnosticData>& diagnostics,
    std::unordered_set<std::string>& seen,
    CompilationDiagnosticData diagnostic
)
{
    std::string key = std::to_string(diagnostic.stage) + "\n" + std::to_string(diagnostic.severity) + "\n" + diagnostic.code.value_or("") + "\n" +
                      diagnostic.moduleName + "\n" + std::to_string(diagnostic.startLine) + ":" + std::to_string(diagnostic.startColumn) + "-" +
                      std::to_string(diagnostic.endLine) + ":" + std::to_string(diagnostic.endColumn) + "\n" + diagnostic.message;
    if (seen.insert(std::move(key)).second)
        diagnostics.push_back(std::move(diagnostic));
}

bool readUtf8ArrayList(JNIEnv* env, jobjectArray values, const char* label, std::vector<std::string>& output)
{
    if (values == nullptr)
        return true;

    const jsize count = env->GetArrayLength(values);
    if (env->ExceptionCheck())
        return false;

    output.reserve(static_cast<size_t>(count));
    for (jsize index = 0; index < count; ++index)
    {
        auto bytes = static_cast<jbyteArray>(env->GetObjectArrayElement(values, index));
        if (env->ExceptionCheck() || bytes == nullptr)
        {
            if (bytes != nullptr)
                env->DeleteLocalRef(bytes);
            if (!env->ExceptionCheck())
                throwNativeException(env, std::string("Native ") + label + " entries must not be null");
            return false;
        }
        std::string value = getUtf8Bytes(env, bytes);
        env->DeleteLocalRef(bytes);
        if (env->ExceptionCheck())
            return false;
        if (value.empty() || !isValidUtf8(value) || value.find('\0') != std::string::npos)
        {
            throwNativeException(env, std::string("Native ") + label + " entries must be non-empty UTF-8 without NUL");
            return false;
        }
        output.push_back(std::move(value));
    }
    return true;
}

bool isLuauIdentifier(std::string_view name)
{
    if (name.empty())
        return false;
    auto isStart = [](char character)
    {
        return (character >= 'a' && character <= 'z') || (character >= 'A' && character <= 'Z') || character == '_';
    };
    auto isContinue = [&](char character)
    {
        return isStart(character) || (character >= '0' && character <= '9');
    };
    if (!isStart(name.front()))
        return false;
    for (char character : name)
    {
        if (!isContinue(character))
            return false;
    }
    static const std::unordered_set<std::string> reserved = {"and",  "break", "do",    "else",     "elseif", "end",    "false",  "for",    "function",
                                                             "if",   "in",    "local", "nil",      "not",    "or",     "repeat", "return", "then",
                                                             "true", "until", "while", "continue", "type",   "export", "declare"};
    return reserved.find(std::string(name)) == reserved.end();
}

struct HostTypeAlias
{
    std::string name;
    std::string declaration;
    // The host module that declared it and where, so a name that loses to another declaration can
    // be reported at its own location.
    std::string moduleName;
    Luau::Location location;
    // An exported alias enters the global type environment; a private one only backs the exported
    // aliases of its own module.
    bool exported = false;
};

/**
 * Copies the top-level type aliases a host module declaration contains. The definition files the
 * type checker loads cannot require anything, so the aliases are inlined instead; a private alias
 * has to come along because an exported one may refer to it.
 */
std::vector<HostTypeAlias> collectHostTypeAliases(const std::string& source, const std::string& moduleName)
{
    Luau::Allocator allocator;
    Luau::AstNameTable names(allocator);
    Luau::ParseOptions options;
    Luau::ParseResult parseResult = Luau::Parser::parse(source.data(), source.size(), names, allocator, options);
    std::vector<HostTypeAlias> aliases;
    if (parseResult.root == nullptr)
        return aliases;

    std::vector<size_t> lineStarts{0};
    for (size_t index = 0; index < source.size(); ++index)
    {
        if (source[index] == '\n')
            lineStarts.push_back(index + 1);
    }
    auto offsetOf = [&](const Luau::Position& position) -> size_t
    {
        if (position.line >= lineStarts.size())
            return source.size();
        return std::min(source.size(), lineStarts[position.line] + position.column);
    };

    for (Luau::AstStat* stat : parseResult.root->body)
    {
        auto* alias = stat->as<Luau::AstStatTypeAlias>();
        if (alias == nullptr)
            continue;
        const size_t begin = offsetOf(alias->location.begin);
        const size_t end = offsetOf(alias->location.end);
        if (end <= begin)
            continue;
        // An exported alias keeps its marker. The type checker persists only exported bindings
        // into the global scope, and that is what makes the alias visible to every definition file
        // the host globals are loaded from; a private alias stays with the file it is inlined into.
        std::string declaration = source.substr(begin, end - begin);
        aliases.push_back({alias->name.value, std::move(declaration), moduleName, alias->location, alias->exported});
    }
    return aliases;
}

/**
 * One host type alias as it lands in the definition file the type checker loads. The span is the
 * declaration's place in that file, so a diagnostic on it can move back to the host declaration.
 */
struct InlinedHostTypeAlias
{
    const HostTypeAlias* alias = nullptr;
    size_t begin = 0;
    size_t end = 0;
};

/**
 * A definition file that carries nothing but the host type aliases, and the map from a position in
 * it back to the host module declaration the alias was copied from. Loading the aliases apart from
 * the globals keeps their errors independent of the globals.
 */
struct HostTypeAliasBlock
{
    std::string source;
    std::vector<size_t> lineStarts{0};
    std::vector<InlinedHostTypeAlias> aliases;

    void append(const HostTypeAlias& alias)
    {
        const InlinedHostTypeAlias inlined{&alias, source.size(), source.size() + alias.declaration.size()};
        source += alias.declaration;
        source += '\n';
        for (size_t index = inlined.begin; index < source.size(); ++index)
        {
            if (source[index] == '\n')
                lineStarts.push_back(index + 1);
        }
        aliases.push_back(inlined);
    }

    size_t offsetOf(const Luau::Position& position) const
    {
        if (position.line >= lineStarts.size())
            return source.size();
        return std::min(source.size(), lineStarts[position.line] + position.column);
    }

    /** The alias whose declaration contains the offset, or the closest one before it. */
    const InlinedHostTypeAlias* find(size_t offset) const
    {
        if (aliases.empty())
            return nullptr;
        const InlinedHostTypeAlias* found = &aliases.front();
        for (const InlinedHostTypeAlias& alias : aliases)
        {
            if (alias.begin > offset)
                break;
            found = &alias;
        }
        return found;
    }
};

/** Moves a byte offset inside one inlined alias back to the host module declaration. */
Luau::Position aliasSourcePosition(const HostTypeAlias& alias, size_t offset)
{
    Luau::Position position = alias.location.begin;
    const size_t limit = std::min(offset, alias.declaration.size());
    for (size_t index = 0; index < limit; ++index)
    {
        if (alias.declaration[index] == '\n')
        {
            position.line++;
            position.column = 0;
        }
        else
        {
            position.column++;
        }
    }
    return position;
}

/**
 * Moves a location inside the alias block back to the host module declaration it was copied from.
 * A position after an alias, such as the newline that separates two declarations, stays with that
 * alias, so an error reported at the end of the file still points at a declaration.
 */
Luau::Location aliasSourceLocation(const HostTypeAliasBlock& block, const Luau::Location& location)
{
    const InlinedHostTypeAlias* inlined = block.find(block.offsetOf(location.begin));
    if (inlined == nullptr)
        return location;
    const auto relative = [&](const Luau::Position& position)
    {
        const size_t offset = block.offsetOf(position);
        return std::min(std::max(offset, inlined->begin), inlined->end) - inlined->begin;
    };
    return Luau::Location{
        aliasSourcePosition(*inlined->alias, relative(location.begin)),
        aliasSourcePosition(*inlined->alias, relative(location.end)),
    };
}

/**
 * Appends one diagnostic per error a definition file reported. When the file carries the host type
 * aliases, each diagnostic is reported against the host module declaration the alias came from.
 */
void appendDefinitionErrors(
    const Luau::LoadDefinitionFileResult& result,
    const std::string& definitionName,
    const std::string& failureMessage,
    const HostTypeAliasBlock* aliasBlock,
    std::vector<CompilationDiagnosticData>& diagnostics
)
{
    const size_t before = diagnostics.size();
    const auto append = [&](int stage, const char* code, const std::string& message, const Luau::Location& location)
    {
        if (aliasBlock != nullptr)
        {
            const InlinedHostTypeAlias* inlined = aliasBlock->find(aliasBlock->offsetOf(location.begin));
            if (inlined != nullptr)
            {
                diagnostics.push_back(
                    locationDiagnostic(stage, DIAGNOSTIC_ERROR, code, inlined->alias->moduleName, message, aliasSourceLocation(*aliasBlock, location))
                );
                return;
            }
        }
        diagnostics.push_back(locationDiagnostic(stage, DIAGNOSTIC_ERROR, code, definitionName, message, location));
    };
    for (const Luau::ParseError& error : result.parseResult.errors)
        append(DIAGNOSTIC_PARSE, "SyntaxError", error.getMessage(), error.getLocation());
    if (result.module != nullptr)
    {
        for (const Luau::TypeError& error : result.module->errors)
        {
            const bool syntax = Luau::get<Luau::SyntaxError>(error) != nullptr;
            append(
                syntax ? DIAGNOSTIC_PARSE : DIAGNOSTIC_TYPE,
                syntax ? "SyntaxError" : "TypeError",
                Luau::toString(error, Luau::TypeErrorToStringOptions{}),
                error.location
            );
        }
    }
    if (diagnostics.size() == before)
    {
        CompilationDiagnosticData diagnostic;
        diagnostic.stage = DIAGNOSTIC_TYPE;
        diagnostic.severity = DIAGNOSTIC_ERROR;
        diagnostic.moduleName = definitionName;
        diagnostic.message = failureMessage;
        diagnostics.push_back(std::move(diagnostic));
    }
}

/**
 * Declares the host's globals to the type checker. The host type aliases are loaded first as a
 * definition file of their own, so their errors are reported once and do not depend on the order of
 * the globals; each global then gets a definition file that declares it with the contract's type
 * expression. The values themselves are pushed into each VM separately.
 *
 * <p>Returns whether the whole contract was declared. A part that fails reports the errors it
 * produced, each with the location of the declaration it came from.
 */
bool declareHostGlobals(
    Luau::Frontend& frontend,
    const std::vector<std::vector<HostTypeAlias>>& hostTypeAliases,
    const std::vector<std::string>& globalNames,
    const std::vector<std::string>& globalTypeExprs,
    std::vector<CompilationDiagnosticData>& diagnostics
)
{
    // A host type that would shadow a builtin such as `string` is left to the builtin, so the type
    // expressions of every global keep their usual meaning, and the first module to declare an
    // exported name owns it. Both decisions are the host's to make, so a name that loses gets a
    // warning at the location it was declared. Two aliases of different modules cannot share a name
    // unless both are exported: only the exported ones enter the global scope, so an inlined
    // private alias would silently capture the references of the other module's aliases.
    HostTypeAliasBlock aliasBlock;
    std::unordered_map<std::string, const HostTypeAlias*> declaredNames;
    bool conflictingAliases = false;
    for (const std::vector<HostTypeAlias>& moduleAliases : hostTypeAliases)
    {
        for (const HostTypeAlias& alias : moduleAliases)
        {
            if (alias.name == "__host_global")
            {
                diagnostics.push_back(locationDiagnostic(
                    DIAGNOSTIC_TYPE,
                    DIAGNOSTIC_WARNING,
                    nullptr,
                    alias.moduleName,
                    "The type alias '__host_global' is ignored: the name is reserved for the host global declarations",
                    alias.location
                ));
                continue;
            }

            const bool builtin = frontend.globals.globalScope->exportedTypeBindings.count(alias.name) != 0;
            if (builtin)
            {
                diagnostics.push_back(locationDiagnostic(
                    DIAGNOSTIC_TYPE,
                    DIAGNOSTIC_WARNING,
                    nullptr,
                    alias.moduleName,
                    "The type alias '" + alias.name + "' is ignored: a builtin type of that name is used instead",
                    alias.location
                ));
                continue;
            }

            const auto [owner, inserted] = declaredNames.emplace(alias.name, &alias);
            if (!inserted)
            {
                const HostTypeAlias& earlier = *owner->second;
                if (earlier.moduleName == alias.moduleName)
                {
                    diagnostics.push_back(locationDiagnostic(
                        DIAGNOSTIC_TYPE,
                        DIAGNOSTIC_WARNING,
                        nullptr,
                        alias.moduleName,
                        "The type alias '" + alias.name + "' is ignored: the host module declares that name more than once",
                        alias.location
                    ));
                }
                else if (earlier.exported && alias.exported)
                {
                    diagnostics.push_back(locationDiagnostic(
                        DIAGNOSTIC_TYPE,
                        DIAGNOSTIC_WARNING,
                        nullptr,
                        alias.moduleName,
                        "The type alias '" + alias.name + "' is ignored: an earlier host module already declares that name",
                        alias.location
                    ));
                }
                else
                {
                    const auto describe = [](const HostTypeAlias& declared)
                    {
                        return std::string(declared.exported ? "exported" : "private") + " type alias '" + declared.name + "' of host module '" +
                               declared.moduleName + "'";
                    };
                    diagnostics.push_back(locationDiagnostic(
                        DIAGNOSTIC_TYPE,
                        DIAGNOSTIC_ERROR,
                        nullptr,
                        alias.moduleName,
                        "The " + describe(alias) + " conflicts with the " + describe(earlier) +
                            ": a private type alias cannot be shared between host modules. Rename one of them or export both",
                        alias.location
                    ));
                    conflictingAliases = true;
                }
                continue;
            }

            aliasBlock.append(alias);
        }
    }
    if (conflictingAliases)
        return false;

    if (!aliasBlock.source.empty())
    {
        const std::string aliasDefinitionName = "@host-types";
        Luau::LoadDefinitionFileResult result = frontend.loadDefinitionFile(
            frontend.globals,
            frontend.globals.globalScope,
            aliasBlock.source,
            aliasDefinitionName,
            /* captureComments */ false,
            /* typeCheckForAutocomplete */ false
        );
        if (!result.success)
        {
            appendDefinitionErrors(result, aliasDefinitionName, "The host type aliases could not be loaded", &aliasBlock, diagnostics);
            return false;
        }
    }

    // A name that cannot be an identifier has no declaration the type checker could add, while the
    // VM still puts the value into the global table. Declaring the rest of the contract would make
    // that part look checked, so the whole contract fails here.
    bool validNames = true;
    for (const std::string& globalName : globalNames)
    {
        if (isLuauIdentifier(globalName))
            continue;
        CompilationDiagnosticData diagnostic;
        diagnostic.stage = DIAGNOSTIC_TYPE;
        diagnostic.severity = DIAGNOSTIC_ERROR;
        diagnostic.moduleName = "@host-global/" + globalName;
        diagnostic.message = "The global '" + globalName + "' cannot be declared: that name is not a Luau identifier";
        diagnostics.push_back(std::move(diagnostic));
        validNames = false;
    }
    if (!validNames)
        return false;

    bool declared = true;
    for (size_t index = 0; index < globalNames.size(); ++index)
    {
        const std::string definition = "type __host_global = " + globalTypeExprs[index] + "\ndeclare " + globalNames[index] + ": __host_global\n";
        const std::string definitionName = "@host-global/" + globalNames[index];
        Luau::LoadDefinitionFileResult result = frontend.loadDefinitionFile(
            frontend.globals,
            frontend.globals.globalScope,
            definition,
            definitionName,
            /* captureComments */ false,
            /* typeCheckForAutocomplete */ false
        );
        if (result.success)
            continue;

        appendDefinitionErrors(
            result, definitionName, "The declaration of global '" + globalNames[index] + "' could not be loaded", nullptr, diagnostics
        );
        declared = false;
    }
    return declared;
}

/**
 * The Java entry points of the host callback hooks. The methods are static and take the hook object
 * first, so the native side keeps one global reference per VM instead of one per hook.
 */
struct HostCallbackSymbols
{
    jclass dispatcher = nullptr;
    jmethodID interrupt = nullptr;
    jmethodID userthread = nullptr;
    jmethodID debugBreak = nullptr;
    jmethodID debugStep = nullptr;
    jmethodID debugInterrupt = nullptr;
    jmethodID debugProtectedError = nullptr;
    jmethodID beforeResume = nullptr;
    jmethodID afterResume = nullptr;
    jmethodID allocated = nullptr;
    jmethodID freed = nullptr;
    jmethodID atomId = nullptr;
    jmethodID finalizerAttached = nullptr;
};

template<size_t Count>
bool resolveStaticMethods(JNIEnv* env, jclass owner, const JniMethod (&methods)[Count])
{
    for (const JniMethod& method : methods)
    {
        *method.target = env->GetStaticMethodID(owner, method.name, method.signature);
        if (*method.target == nullptr)
            return false;
    }
    return true;
}

const HostCallbackSymbols* hostCallbackSymbols(JNIEnv* env)
{
    static HostCallbackSymbols symbols;
    static std::atomic<bool> resolved{false};
    if (resolved.load(std::memory_order_acquire))
        return &symbols;

    static std::mutex mutex;
    const std::lock_guard<std::mutex> lock(mutex);
    if (resolved.load(std::memory_order_relaxed))
        return &symbols;

    symbols.dispatcher = resolveClass(env, "io/github/leawind/luau/internal/jni/NativeHostCallbacks");
    if (symbols.dispatcher == nullptr)
    {
        if (env->ExceptionCheck())
            env->ExceptionClear();
        return nullptr;
    }

    const JniMethod methods[] = {
        {"interrupt", "(Lio/github/leawind/luau/v1/api/runtime/HostCallbacks;I)Z", &symbols.interrupt},
        {"userthread", "(Lio/github/leawind/luau/v1/api/runtime/HostCallbacks;JJ)V", &symbols.userthread},
        {"debugBreak", "(Lio/github/leawind/luau/v1/api/runtime/HostCallbacks;JI)V", &symbols.debugBreak},
        {"debugStep", "(Lio/github/leawind/luau/v1/api/runtime/HostCallbacks;JI)V", &symbols.debugStep},
        {"debugInterrupt", "(Lio/github/leawind/luau/v1/api/runtime/HostCallbacks;JJ)V", &symbols.debugInterrupt},
        {"debugProtectedError",
         "(Lio/github/leawind/luau/v1/api/runtime/HostCallbacks;JLio/github/leawind/luau/internal/jni/NativeErrorValue;)V",
         &symbols.debugProtectedError},
        {"beforeResume", "(Lio/github/leawind/luau/v1/api/runtime/HostCallbacks;)V", &symbols.beforeResume},
        {"afterResume", "(Lio/github/leawind/luau/v1/api/runtime/HostCallbacks;)V", &symbols.afterResume},
        {"allocated", "(Lio/github/leawind/luau/v1/api/runtime/HostCallbacks;JJJIII)V", &symbols.allocated},
        {"freed", "(Lio/github/leawind/luau/v1/api/runtime/HostCallbacks;J)V", &symbols.freed},
        {"atomId", "(Lio/github/leawind/luau/v1/api/runtime/HostCallbacks;[B)I", &symbols.atomId},
        {"finalizerAttached", "(Lio/github/leawind/luau/v1/api/runtime/HostCallbacks;JJ)V", &symbols.finalizerAttached},
    };
    if (!resolveStaticMethods(env, symbols.dispatcher, methods))
    {
        env->DeleteGlobalRef(symbols.dispatcher);
        symbols.dispatcher = nullptr;
        if (env->ExceptionCheck())
            env->ExceptionClear();
        return nullptr;
    }

    resolved.store(true, std::memory_order_release);
    return &symbols;
}

/**
 * Runs one hook on the instance that owns `state`. A null hook object returns before any JNI call,
 * which is what keeps the unhooked VM free of boundary crossings.
 */
template<typename Callback>
void invokeHostCallbackOn(NativeScriptInstance* instance, const Callback& callback)
{
    if (instance == nullptr || instance->hostCallbacks == nullptr)
        return;
    JNIEnv* env = instance->environment();
    if (env == nullptr)
        return;
    const HostCallbackSymbols* symbols = hostCallbackSymbols(env);
    if (symbols == nullptr)
        return;
    callback(env, symbols, instance->hostCallbacks);
    // The Java side catches what a hook throws; a JNI-level failure would otherwise stay pending
    // and surface at the next unrelated call.
    if (env->ExceptionCheck())
        env->ExceptionClear();
}

template<typename Callback>
void invokeHostCallback(lua_State* state, const Callback& callback)
{
    invokeHostCallbackOn(static_cast<NativeScriptInstance*>(lua_getthreaddata(state)), callback);
}

bool hostInterrupt(lua_State* state, int gcState)
{
    auto* instance = static_cast<NativeScriptInstance*>(lua_getthreaddata(state));
    if (instance == nullptr || instance->hostCallbacks == nullptr)
        return false;
    JNIEnv* env = instance->environment();
    if (env == nullptr)
        return false;
    const HostCallbackSymbols* symbols = hostCallbackSymbols(env);
    if (symbols == nullptr)
        return false;

    const jboolean interrupted =
        env->CallStaticBooleanMethod(symbols->dispatcher, symbols->interrupt, instance->hostCallbacks, static_cast<jint>(gcState));
    if (env->ExceptionCheck())
    {
        // A hook that failed cannot decline to stop the script, so the failure reads as an interrupt.
        env->ExceptionClear();
        return true;
    }
    return interrupted == JNI_TRUE;
}

void hostUserThread(lua_State* parent, lua_State* child)
{
    auto* instance = static_cast<NativeScriptInstance*>(lua_getthreaddata(parent != nullptr ? parent : child));
    if (instance == nullptr && parent != nullptr && child != nullptr && child != parent)
        instance = static_cast<NativeScriptInstance*>(lua_getthreaddata(child));
    if (instance == nullptr)
        return;
    // A destroyed thread was forgotten right after this report, so its identity is still readable.
    const jlong parentId = parent == nullptr ? 0 : instance->debugState.threadId(parent);
    const jlong threadId = instance->debugState.findThreadId(child);
    invokeHostCallbackOn(
        instance,
        [parentId, threadId](JNIEnv* env, const HostCallbackSymbols* symbols, jobject callbacks)
        {
            env->CallStaticVoidMethod(symbols->dispatcher, symbols->userthread, callbacks, parentId, threadId);
        }
    );
}

void hostDebugBreak(lua_State* state, int currentLine)
{
    auto* instance = static_cast<NativeScriptInstance*>(lua_getthreaddata(state));
    if (instance == nullptr)
        return;
    const jlong threadId = instance->debugState.threadId(state);
    invokeHostCallbackOn(
        instance,
        [threadId, currentLine](JNIEnv* env, const HostCallbackSymbols* symbols, jobject callbacks)
        {
            env->CallStaticVoidMethod(symbols->dispatcher, symbols->debugBreak, callbacks, threadId, static_cast<jint>(currentLine));
        }
    );
}

void hostDebugStep(lua_State* state, int currentLine)
{
    auto* instance = static_cast<NativeScriptInstance*>(lua_getthreaddata(state));
    if (instance == nullptr)
        return;
    const jlong threadId = instance->debugState.threadId(state);
    invokeHostCallbackOn(
        instance,
        [threadId, currentLine](JNIEnv* env, const HostCallbackSymbols* symbols, jobject callbacks)
        {
            env->CallStaticVoidMethod(symbols->dispatcher, symbols->debugStep, callbacks, threadId, static_cast<jint>(currentLine));
        }
    );
}

void hostDebugInterrupt(lua_State* state, lua_State* suspended)
{
    auto* instance = static_cast<NativeScriptInstance*>(lua_getthreaddata(state));
    if (instance == nullptr)
        return;
    const jlong threadId = instance->debugState.threadId(state);
    const jlong suspendedId = suspended == nullptr ? 0 : instance->debugState.threadId(suspended);
    invokeHostCallbackOn(
        instance,
        [threadId, suspendedId](JNIEnv* env, const HostCallbackSymbols* symbols, jobject callbacks)
        {
            env->CallStaticVoidMethod(symbols->dispatcher, symbols->debugInterrupt, callbacks, threadId, suspendedId);
        }
    );
}

void hostDebugProtectedError(lua_State* state)
{
    auto* instance = static_cast<NativeScriptInstance*>(lua_getthreaddata(state));
    if (instance == nullptr)
        return;
    JNIEnv* env = instance->environment();
    if (env == nullptr)
        return;
    const HostCallbackSymbols* symbols = hostCallbackSymbols(env);
    if (symbols == nullptr || instance->hostCallbacks == nullptr)
        return;

    // Luau calls this hook while the value it raised still sits on top of the thread stack, which is
    // the only place a pcall-swallowed error stays observable.
    jobject error = nullptr;
    if (lua_gettop(state) > 0)
        error = decodeErrorValue(env, state, false);
    if (error == nullptr && env->ExceptionCheck())
        env->ExceptionClear();
    const jlong threadId = instance->debugState.threadId(state);
    env->CallStaticVoidMethod(symbols->dispatcher, symbols->debugProtectedError, instance->hostCallbacks, threadId, error);
    if (error != nullptr)
        env->DeleteLocalRef(error);
    if (env->ExceptionCheck())
        env->ExceptionClear();
}

void hostBeforeResume(lua_State* state)
{
    invokeHostCallback(
        state,
        [](JNIEnv* env, const HostCallbackSymbols* symbols, jobject callbacks)
        {
            env->CallStaticVoidMethod(symbols->dispatcher, symbols->beforeResume, callbacks);
        }
    );
}

void hostAfterResume(lua_State* state)
{
    invokeHostCallback(
        state,
        [](JNIEnv* env, const HostCallbackSymbols* symbols, jobject callbacks)
        {
            env->CallStaticVoidMethod(symbols->dispatcher, symbols->afterResume, callbacks);
        }
    );
}

void hostAllocate(lua_State* state, void* block, size_t oldSize, size_t newSize, uint8_t memCat, int tt, int tag)
{
    invokeHostCallback(
        state,
        [&](JNIEnv* env, const HostCallbackSymbols* symbols, jobject callbacks)
        {
            env->CallStaticVoidMethod(
                symbols->dispatcher,
                symbols->allocated,
                callbacks,
                static_cast<jlong>(reinterpret_cast<intptr_t>(block)),
                static_cast<jlong>(oldSize),
                static_cast<jlong>(newSize),
                static_cast<jint>(memCat),
                static_cast<jint>(tt),
                static_cast<jint>(tag)
            );
        }
    );
}

void hostFree(lua_State* state, void* block)
{
    invokeHostCallback(
        state,
        [&](JNIEnv* env, const HostCallbackSymbols* symbols, jobject callbacks)
        {
            env->CallStaticVoidMethod(symbols->dispatcher, symbols->freed, callbacks, static_cast<jlong>(reinterpret_cast<intptr_t>(block)));
        }
    );
}

int16_t hostAtom(lua_State* state, const char* data, size_t length)
{
    auto* instance = static_cast<NativeScriptInstance*>(lua_getthreaddata(state));
    if (instance == nullptr || instance->hostCallbacks == nullptr || data == nullptr)
        return -1;
    JNIEnv* env = instance->environment();
    if (env == nullptr)
        return -1;
    const HostCallbackSymbols* symbols = hostCallbackSymbols(env);
    if (symbols == nullptr)
        return -1;

    // Luau strings are arbitrary byte sequences, so the hook receives the bytes rather than a text
    // decoding that would merge distinct strings onto one atom id.
    jbyteArray value = newByteArray(env, std::string_view(data, length));
    if (value == nullptr)
    {
        if (env->ExceptionCheck())
            env->ExceptionClear();
        return -1;
    }
    const jint atom = env->CallStaticIntMethod(symbols->dispatcher, symbols->atomId, instance->hostCallbacks, value);
    env->DeleteLocalRef(value);
    if (env->ExceptionCheck())
    {
        env->ExceptionClear();
        return -1;
    }
    return static_cast<int16_t>(atom);
}

void hostFinalizer(lua_State* state, lua_State* co)
{
    auto* instance = static_cast<NativeScriptInstance*>(lua_getthreaddata(state));
    if (instance == nullptr)
        return;
    const jlong ownerId = instance->debugState.threadId(state);
    const jlong coroutineId = instance->debugState.threadId(co);
    invokeHostCallbackOn(
        instance,
        [ownerId, coroutineId](JNIEnv* env, const HostCallbackSymbols* symbols, jobject callbacks)
        {
            env->CallStaticVoidMethod(symbols->dispatcher, symbols->finalizerAttached, callbacks, ownerId, coroutineId);
        }
    );
}

/** Storage the compile option strings live in while luau_compile reads them. */
struct CompileStringArray
{
    std::vector<std::string> storage;
    std::vector<const char*> pointers;

    void assign(std::vector<std::string> values)
    {
        storage = std::move(values);
        pointers.clear();
        pointers.reserve(storage.size() + 1);
        for (const std::string& value : storage)
            pointers.push_back(value.c_str());
        pointers.push_back(nullptr);
    }

    const char* const* data() const
    {
        return storage.empty() ? nullptr : pointers.data();
    }
};

bool readUtf8Strings(JNIEnv* env, jobjectArray values, const char* label, CompileStringArray& output)
{
    std::vector<std::string> strings;
    if (values != nullptr)
    {
        const jsize count = env->GetArrayLength(values);
        if (env->ExceptionCheck())
            return false;
        strings.reserve(static_cast<size_t>(count));
        for (jsize index = 0; index < count; ++index)
        {
            auto bytes = static_cast<jbyteArray>(env->GetObjectArrayElement(values, index));
            if (bytes == nullptr)
            {
                if (!env->ExceptionCheck())
                    throwNativeException(env, std::string("Native compile option ") + label + " entries must not be null");
                return false;
            }
            std::string value = getUtf8Bytes(env, bytes);
            env->DeleteLocalRef(bytes);
            if (env->ExceptionCheck())
                return false;
            if (value.find('\0') != std::string::npos)
            {
                throwNativeException(env, std::string("Native compile option ") + label + " entries must not contain NUL");
                return false;
            }
            strings.push_back(std::move(value));
        }
    }
    output.assign(std::move(strings));
    return true;
}

bool readOptionalUtf8(JNIEnv* env, jbyteArray value, const char* label, std::optional<std::string>& output)
{
    output.reset();
    if (value == nullptr)
        return true;
    std::string text = getUtf8Bytes(env, value);
    if (env->ExceptionCheck())
        return false;
    if (text.find('\0') != std::string::npos)
    {
        throwNativeException(env, std::string("Native compile option ") + label + " must not contain NUL");
        return false;
    }
    output = std::move(text);
    return true;
}

/**
 * The Java callbacks of one compilation. lua_CompileOptions passes no userdata to its callbacks, so
 * the context is found through thread local storage for the duration of luau_compile; a nested
 * compilation restores the outer context when it finishes.
 */
struct CompileCallbackContext
{
    JNIEnv* env = nullptr;
    jobject typeCallback = nullptr;
    jobject constantCallback = nullptr;
    jthrowable pendingException = nullptr;
    bool exceptionPending = false;
    // The constant of the callback that is running right now. Upstream hands the callback a
    // pointer to storage that dies with the call, so a handle is only usable while it is this one.
    lua_CompileConstant* activeConstant = nullptr;
    std::deque<std::string> ownedStrings;
};

thread_local CompileCallbackContext* activeCompileCallbacks = nullptr;

struct CompileCallbackScope
{
    explicit CompileCallbackScope(CompileCallbackContext* context)
        : previous(activeCompileCallbacks)
    {
        activeCompileCallbacks = context;
    }

    ~CompileCallbackScope()
    {
        activeCompileCallbacks = previous;
    }

    CompileCallbackContext* previous;
};

/** Records the exception a callback threw so luau_compile can finish and the caller can get it. */
void captureCallbackException(CompileCallbackContext& context)
{
    if (context.exceptionPending)
    {
        context.env->ExceptionClear();
        return;
    }

    context.exceptionPending = true;
    jthrowable exception = context.env->ExceptionOccurred();
    if (exception != nullptr)
    {
        context.pendingException = static_cast<jthrowable>(context.env->NewGlobalRef(exception));
        context.env->DeleteLocalRef(exception);
    }
    context.env->ExceptionClear();
}

int libraryMemberTypeCallback(const char* library, const char* member)
{
    CompileCallbackContext* context = activeCompileCallbacks;
    if (context == nullptr || context->typeCallback == nullptr || context->exceptionPending)
        return LBC_TYPE_ANY;

    JNIEnv* env = context->env;
    const JniSymbols* symbols = jniSymbols(env);
    if (symbols == nullptr)
    {
        captureCallbackException(*context);
        return LBC_TYPE_ANY;
    }

    jstring libraryName = newJavaUtf8String(env, library != nullptr ? std::string_view(library) : std::string_view());
    jstring memberName = newJavaUtf8String(env, member != nullptr ? std::string_view(member) : std::string_view());
    if (env->ExceptionCheck() || libraryName == nullptr || memberName == nullptr)
    {
        if (libraryName != nullptr)
            env->DeleteLocalRef(libraryName);
        if (memberName != nullptr)
            env->DeleteLocalRef(memberName);
        captureCallbackException(*context);
        return LBC_TYPE_ANY;
    }

    jint result = env->CallIntMethod(context->typeCallback, symbols->libraryMemberTypeApply, libraryName, memberName);
    env->DeleteLocalRef(libraryName);
    env->DeleteLocalRef(memberName);
    if (env->ExceptionCheck())
    {
        captureCallbackException(*context);
        return LBC_TYPE_ANY;
    }
    return static_cast<int>(result);
}

void libraryMemberConstantCallback(const char* library, const char* member, lua_CompileConstant* constant)
{
    CompileCallbackContext* context = activeCompileCallbacks;
    if (context == nullptr || context->constantCallback == nullptr || context->exceptionPending || constant == nullptr)
        return;

    JNIEnv* env = context->env;
    const JniSymbols* symbols = jniSymbols(env);
    if (symbols == nullptr)
    {
        captureCallbackException(*context);
        return;
    }

    jstring libraryName = newJavaUtf8String(env, library != nullptr ? std::string_view(library) : std::string_view());
    jstring memberName = newJavaUtf8String(env, member != nullptr ? std::string_view(member) : std::string_view());
    if (env->ExceptionCheck() || libraryName == nullptr || memberName == nullptr)
    {
        if (libraryName != nullptr)
            env->DeleteLocalRef(libraryName);
        if (memberName != nullptr)
            env->DeleteLocalRef(memberName);
        captureCallbackException(*context);
        return;
    }

    jobject constantObject =
        env->NewObject(symbols->compileConstant, symbols->compileConstantConstructor, static_cast<jlong>(reinterpret_cast<intptr_t>(constant)));
    if (env->ExceptionCheck() || constantObject == nullptr)
    {
        env->DeleteLocalRef(libraryName);
        env->DeleteLocalRef(memberName);
        captureCallbackException(*context);
        return;
    }

    context->activeConstant = constant;
    env->CallVoidMethod(context->constantCallback, symbols->libraryMemberConstantApply, libraryName, memberName, constantObject);
    context->activeConstant = nullptr;
    env->DeleteLocalRef(constantObject);
    env->DeleteLocalRef(libraryName);
    env->DeleteLocalRef(memberName);
    if (env->ExceptionCheck())
        captureCallbackException(*context);
}

/** Runs luau_compile with one option set and validates the bytecode it produced. */
jobject compileSource(
    JNIEnv* env,
    const std::string& chunk,
    const std::string& source,
    lua_CompileOptions& options,
    CompileCallbackContext* callbacks
)
{
    size_t bytecodeSize = 0;
    BytecodePtr bytecode(nullptr, &std::free);
    {
        CompileCallbackScope scope(callbacks);
        bytecode.reset(luau_compile(source.data(), source.size(), &options, &bytecodeSize));
    }

    if (callbacks != nullptr && callbacks->exceptionPending)
    {
        if (callbacks->pendingException != nullptr)
        {
            env->Throw(callbacks->pendingException);
            env->DeleteGlobalRef(callbacks->pendingException);
        }
        else
        {
            throwNativeException(env, "A compile option callback failed");
        }
        return nullptr;
    }

    if (bytecode == nullptr || bytecodeSize == 0)
    {
        throwNativeException(env, "Luau compiler returned no bytecode");
        return nullptr;
    }

    // luau_compile reports a failed compilation as a zero version byte followed by its own error
    // text; handing that text back unchanged keeps the diagnostic in the form the compiler wrote.
    if (static_cast<unsigned char>(bytecode.get()[0]) == 0)
    {
        jbyteArray errorText = newByteArray(env, std::string_view(bytecode.get() + 1, bytecodeSize - 1));
        if (errorText == nullptr)
            return nullptr;
        return newCompilationResult(env, nullptr, errorText);
    }

    LuaStatePtr validationState(luaL_newstate());
    if (validationState == nullptr)
    {
        throwNativeException(env, "Failed to create a Luau validation state");
        return nullptr;
    }

    // The "=" prefix makes the chunk name explicit, so a load failure names the module instead of
    // wrapping it in the [string "..."] form luaO_chunkid uses for a literal chunk.
    const std::string validationChunk = "=" + chunk;
    const int loadStatus = luau_load(validationState.get(), validationChunk.c_str(), bytecode.get(), bytecodeSize, 0);
    if (loadStatus != LUA_OK)
    {
        throwNativeException(env, luaError(validationState.get()));
        return nullptr;
    }

    jbyteArray result = env->NewByteArray(static_cast<jsize>(bytecodeSize));
    if (result == nullptr)
        return nullptr;
    env->SetByteArrayRegion(result, 0, static_cast<jsize>(bytecodeSize), reinterpret_cast<const jbyte*>(bytecode.get()));
    return newCompilationResult(env, result, nullptr);
}

// -----------------------------------------------------------------------------------------------
// Debugger access to the paused VM
//
// The Java API addresses a coroutine by a native identifier and a call frame by the level within
// that coroutine; both resolve through the coroutine set the userthread callback maintains above.
// A closure read out of the VM is retained through a registry reference for as long as the pause
// lasts, so a caller can read its upvalues after the value left the stack.
// -----------------------------------------------------------------------------------------------

std::string debugText(const char* text)
{
    return text == nullptr ? std::string() : std::string(text);
}

NativeScriptInstance* requireDebugInstance(JNIEnv* env, jlong handle, bool requirePaused)
{
    auto* instance = reinterpret_cast<NativeScriptInstance*>(static_cast<intptr_t>(handle));
    if (instance == nullptr)
    {
        throwNativeException(env, "Script instance handle is null");
        return nullptr;
    }
    if (instance->faulted)
    {
        throwNativeException(env, "Script instance is faulted");
        return nullptr;
    }
    if (requirePaused && !instance->paused)
    {
        throwNativeException(env, "Script instance is not in a debugger pause");
        return nullptr;
    }
    return instance;
}

lua_State* requireDebugThread(JNIEnv* env, NativeScriptInstance& instance, jlong threadId)
{
    const auto found = instance.debugState.threads.find(threadId);
    if (found == instance.debugState.threads.end())
    {
        throwNativeException(env, "Debugger thread handle is no longer valid");
        return nullptr;
    }
    return found->second;
}

int debugPausedIndex(const NativeScriptInstance& instance, lua_State* thread)
{
    for (size_t index = 0; index < instance.pausedThreads.size(); ++index)
    {
        if (instance.pausedThreads[index] == thread)
            return static_cast<int>(index);
    }
    return -1;
}

jobject newNativeDebugThread(JNIEnv* env, jlong id, int status, int pausedIndex, int stackDepth)
{
    const JniSymbols* symbols = jniSymbols(env);
    if (symbols == nullptr)
        return nullptr;
    return env->NewObject(
        symbols->debugThread,
        symbols->debugThreadConstructor,
        id,
        static_cast<jint>(status),
        static_cast<jint>(pausedIndex),
        static_cast<jint>(stackDepth)
    );
}

/** Retains the closure at index and returns the handle that resolves it while the pause lasts. */
jlong debugFunctionHandle(NativeScriptInstance& instance, lua_State* state, int index)
{
    const int absolute = lua_absindex(state, index);
    const void* pointer = lua_topointer(state, absolute);
    if (pointer == nullptr)
        return 0;
    const auto existing = instance.debugState.functionHandles.find(pointer);
    if (existing != instance.debugState.functionHandles.end())
        return existing->second;

    const int reference = lua_ref(state, absolute);
    if (reference == LUA_REFNIL)
        return 0;
    const jlong handle = instance.debugState.nextFunctionHandle++;
    instance.debugState.functionHandles.emplace(pointer, handle);
    instance.debugState.functionRefs.emplace(handle, reference);
    return handle;
}

jobject newNativeDebugFunction(JNIEnv* env, jlong handle, const lua_Debug& info)
{
    const JniSymbols* symbols = jniSymbols(env);
    if (symbols == nullptr)
        return nullptr;
    jbyteArray name = newByteArray(env, debugText(info.name));
    jbyteArray source = newByteArray(env, debugText(info.source));
    if (name == nullptr || source == nullptr)
    {
        if (name != nullptr)
            env->DeleteLocalRef(name);
        if (source != nullptr)
            env->DeleteLocalRef(source);
        return nullptr;
    }
    jobject result = env->NewObject(
        symbols->debugFunction,
        symbols->debugFunctionConstructor,
        handle,
        name,
        source,
        static_cast<jint>(info.linedefined),
        static_cast<jint>(info.protoid),
        static_cast<jint>(info.bytecodeid),
        static_cast<jint>(info.nupvals)
    );
    env->DeleteLocalRef(name);
    env->DeleteLocalRef(source);
    return result;
}

/** Retains the closure on top of the stack and describes it. */
jobject newDebugFunctionFromTop(JNIEnv* env, NativeScriptInstance& instance, lua_State* state)
{
    lua_Debug info{};
    // The p group fills protoid and bytecodeid, the identity a debugger compares closures by.
    if (lua_getinfo(state, -1, "nslup", &info) == 0)
        return nullptr;
    const jlong handle = debugFunctionHandle(instance, state, -1);
    if (handle == 0)
        return nullptr;
    return newNativeDebugFunction(env, handle, info);
}

jobject newNativeDebugValue(
    JNIEnv* env,
    int kind,
    jobject data,
    jobject function,
    jobject thread,
    std::string_view typeName,
    std::string_view description,
    jlong identity
)
{
    const JniSymbols* symbols = jniSymbols(env);
    if (symbols == nullptr)
        return nullptr;
    jbyteArray typeNameBytes = newByteArray(env, typeName);
    jbyteArray descriptionBytes = newByteArray(env, description);
    if (typeNameBytes == nullptr || descriptionBytes == nullptr)
    {
        if (typeNameBytes != nullptr)
            env->DeleteLocalRef(typeNameBytes);
        if (descriptionBytes != nullptr)
            env->DeleteLocalRef(descriptionBytes);
        return nullptr;
    }
    jobject result = env->NewObject(
        symbols->debugValue,
        symbols->debugValueConstructor,
        static_cast<jint>(kind),
        data,
        function,
        thread,
        typeNameBytes,
        descriptionBytes,
        identity
    );
    env->DeleteLocalRef(typeNameBytes);
    env->DeleteLocalRef(descriptionBytes);
    return result;
}

jobject newNativeDebugVariable(JNIEnv* env, std::string_view name, jobject value)
{
    const JniSymbols* symbols = jniSymbols(env);
    if (symbols == nullptr)
        return nullptr;
    jbyteArray nameBytes = newByteArray(env, name);
    if (nameBytes == nullptr)
        return nullptr;
    jobject result = env->NewObject(symbols->debugVariable, symbols->debugVariableConstructor, nameBytes, value);
    env->DeleteLocalRef(nameBytes);
    return result;
}

jobject newNativeDebugFrame(JNIEnv* env, const lua_Debug& frame, jobject function, bool customExecution, bool inCustomExecution)
{
    const JniSymbols* symbols = jniSymbols(env);
    if (symbols == nullptr)
        return nullptr;
    jbyteArray source = newByteArray(env, debugText(frame.source));
    jbyteArray shortSource = newByteArray(env, debugText(frame.short_src));
    jbyteArray what = newByteArray(env, debugText(frame.what));
    jbyteArray functionName = newByteArray(env, debugText(frame.name));
    if (source == nullptr || shortSource == nullptr || what == nullptr || functionName == nullptr)
    {
        if (source != nullptr)
            env->DeleteLocalRef(source);
        if (shortSource != nullptr)
            env->DeleteLocalRef(shortSource);
        if (what != nullptr)
            env->DeleteLocalRef(what);
        if (functionName != nullptr)
            env->DeleteLocalRef(functionName);
        return nullptr;
    }
    jobject result = env->NewObject(
        symbols->debugFrame,
        symbols->debugFrameConstructor,
        source,
        shortSource,
        what,
        functionName,
        static_cast<jint>(frame.linedefined),
        static_cast<jint>(frame.currentline),
        static_cast<jint>(frame.protoid),
        static_cast<jint>(frame.bytecodeid),
        static_cast<jint>(frame.nupvals),
        static_cast<jint>(frame.nparams),
        static_cast<jboolean>(frame.isvararg != 0),
        static_cast<jboolean>(customExecution),
        static_cast<jboolean>(inCustomExecution),
        function
    );
    env->DeleteLocalRef(source);
    env->DeleteLocalRef(shortSource);
    env->DeleteLocalRef(what);
    env->DeleteLocalRef(functionName);
    return result;
}

/**
 * Reads one value for the debugger. Data values travel as the usual value types; a function or a
 * coroutine becomes a handle, and a value the data boundary cannot represent (a table with a
 * metatable, userdata) becomes an opaque reference instead of failing the read.
 */
jobject convertDebugValue(JNIEnv* env, NativeScriptInstance& instance, lua_State* state, int index, ValueCodecContext& context, size_t depth)
{
    const int absolute = lua_absindex(state, index);
    const int type = lua_type(state, absolute);
    if (type == LUA_TFUNCTION)
    {
        lua_pushvalue(state, absolute);
        jobject function = newDebugFunctionFromTop(env, instance, state);
        lua_pop(state, 1);
        if (function == nullptr)
            return nullptr;
        jobject result = newNativeDebugValue(env, DEBUG_VALUE_FUNCTION, nullptr, function, nullptr, {}, {}, 0);
        env->DeleteLocalRef(function);
        return result;
    }
    if (type == LUA_TTHREAD)
    {
        lua_State* thread = lua_tothread(state, absolute);
        jobject record = newNativeDebugThread(
            env, instance.debugState.threadId(thread), lua_status(thread), debugPausedIndex(instance, thread), lua_stackdepth(thread)
        );
        if (record == nullptr)
            return nullptr;
        jobject result = newNativeDebugValue(env, DEBUG_VALUE_THREAD, nullptr, nullptr, record, {}, {}, 0);
        env->DeleteLocalRef(record);
        return result;
    }
    const jlong identity = static_cast<jlong>(reinterpret_cast<intptr_t>(lua_topointer(state, absolute)));
    if (type == LUA_TTABLE && lua_getmetatable(state, absolute))
    {
        lua_pop(state, 1);
        // A table with a metatable keeps its own entries and its metatable as data copies, so the
        // object a paused program holds stays readable instead of turning into a type name.
        const bool previousForce = context.forceDataTables;
        const bool previousSnapshot = context.debugSnapshot;
        context.forceDataTables = true;
        context.debugSnapshot = true;
        jobject data = convertValue(env, state, absolute, context, depth);
        context.forceDataTables = previousForce;
        context.debugSnapshot = previousSnapshot;
        if (data == nullptr)
        {
            if (env->ExceptionCheck())
                return nullptr;
            context.error.clear();
            context.limitExceeded = false;
            return newNativeDebugValue(env, DEBUG_VALUE_OPAQUE, nullptr, nullptr, nullptr, "table", "table with a metatable", identity);
        }
        jobject result = newNativeDebugValue(env, DEBUG_VALUE_DATA, data, nullptr, nullptr, {}, {}, 0);
        env->DeleteLocalRef(data);
        return result;
    }
    if (type == LUA_TTABLE || type == LUA_TNIL || type == LUA_TBOOLEAN || type == LUA_TNUMBER || type == LUA_TSTRING || type == LUA_TBUFFER ||
        type == LUA_TVECTOR)
    {
        jobject data = convertValue(env, state, absolute, context, depth);
        if (data == nullptr && type == LUA_TTABLE && !env->ExceptionCheck())
        {
            context.error.clear();
            context.limitExceeded = false;
            return newNativeDebugValue(env, DEBUG_VALUE_OPAQUE, nullptr, nullptr, nullptr, "table", "table is not representable as data", identity);
        }
        if (data == nullptr)
            return nullptr;
        jobject result = newNativeDebugValue(env, DEBUG_VALUE_DATA, data, nullptr, nullptr, {}, {}, 0);
        env->DeleteLocalRef(data);
        return result;
    }
    return newNativeDebugValue(
        env, DEBUG_VALUE_OPAQUE, nullptr, nullptr, nullptr, lua_typename(state, type), "value kind has no host representation", identity
    );
}

jobjectArray debugThreadsImpl(JNIEnv* env, jlong handle)
{
    NativeScriptInstance* instance = requireDebugInstance(env, handle, true);
    if (instance == nullptr)
        return nullptr;
    const JniSymbols* symbols = jniSymbols(env);
    if (symbols == nullptr)
        return nullptr;

    std::vector<jlong> ids;
    ids.reserve(instance->debugState.threads.size());
    for (const auto& entry : instance->debugState.threads)
    {
        // The main state is only the first coroutine's parent; the program cannot reach it, so it is
        // not a coroutine the debugger lists.
        if (entry.second == instance->debugState.mainState)
            continue;
        ids.push_back(entry.first);
    }
    std::sort(ids.begin(), ids.end());

    jobjectArray result = env->NewObjectArray(static_cast<jsize>(ids.size()), symbols->debugThread, nullptr);
    if (result == nullptr)
        return nullptr;
    for (size_t index = 0; index < ids.size(); ++index)
    {
        lua_State* thread = instance->debugState.threads.find(ids[index])->second;
        jobject record = newNativeDebugThread(env, ids[index], lua_status(thread), debugPausedIndex(*instance, thread), lua_stackdepth(thread));
        if (record == nullptr)
        {
            env->DeleteLocalRef(result);
            return nullptr;
        }
        env->SetObjectArrayElement(result, static_cast<jsize>(index), record);
        env->DeleteLocalRef(record);
        if (env->ExceptionCheck())
        {
            env->DeleteLocalRef(result);
            return nullptr;
        }
    }
    return result;
}

jint debugStackDepthImpl(JNIEnv* env, jlong handle, jlong threadId)
{
    NativeScriptInstance* instance = requireDebugInstance(env, handle, true);
    if (instance == nullptr)
        return -1;
    lua_State* thread = requireDebugThread(env, *instance, threadId);
    if (thread == nullptr)
        return -1;
    return static_cast<jint>(lua_stackdepth(thread));
}

/**
 * A read the debugger performs while the VM holds a paused frame.
 *
 * The inspection APIs find the current instruction by subtracting one instruction from `savedpc`,
 * the convention the VM establishes for debug callbacks. A suspended thread keeps `savedpc` at the
 * instruction it is about to run instead, both when it stopped for the debugger and when it yielded,
 * so the read has to happen inside an inspection hook: `lua_callhook` accepts a thread in break or
 * yield state, advances `savedpc` for the duration of the call and restores it afterwards.
 */
struct PausedRead
{
    void (*run)(lua_State* state, void* data) = nullptr;
    void* data = nullptr;
};

template<typename Body>
struct PausedReadBody
{
    static void call(lua_State* state, void* data)
    {
        (*static_cast<Body*>(data))(state);
    }
};

inline void pausedReadHook(lua_State* state, lua_Debug* debug)
{
    auto* read = static_cast<PausedRead*>(debug->userdata);
    read->run(state, read->data);
}

template<typename Body>
void runAtPausedFrame(lua_State* thread, Body body)
{
    const int status = lua_status(thread);
    if (status != LUA_BREAK && status != LUA_YIELD)
    {
        body(thread);
        return;
    }

    PausedRead read{&PausedReadBody<Body>::call, &body};
    lua_callhook(thread, pausedReadHook, &read);
}

jobject debugFrameInfoImpl(JNIEnv* env, jlong handle, jlong threadId, jint level)
{
    NativeScriptInstance* instance = requireDebugInstance(env, handle, true);
    if (instance == nullptr)
        return nullptr;
    if (level < 0)
    {
        throwNativeException(env, "Debugger frame level must not be negative");
        return nullptr;
    }
    lua_State* thread = requireDebugThread(env, *instance, threadId);
    if (thread == nullptr)
        return nullptr;

    jobject result = nullptr;
    runAtPausedFrame(
        thread,
        [&](lua_State* state)
        {
            const int top = lua_gettop(state);
            lua_Debug frame{};
            if (lua_getinfo(state, level, "nsluafp", &frame) == 0)
            {
                lua_settop(state, top);
                return;
            }
            jobject function = newDebugFunctionFromTop(env, *instance, state);
            const bool customExecution = lua_hascustomexecution(state, level) != 0;
            const bool inCustomExecution = lua_incustomexecution(state, level) != 0;
            lua_settop(state, top);
            if (function != nullptr)
            {
                result = newNativeDebugFrame(env, frame, function, customExecution, inCustomExecution);
                env->DeleteLocalRef(function);
            }
        }
    );
    return env->ExceptionCheck() ? nullptr : result;
}

jobject debugVariableImpl(JNIEnv* env, jlong handle, jlong threadId, jint level, jint index, bool argument)
{
    NativeScriptInstance* instance = requireDebugInstance(env, handle, true);
    if (instance == nullptr)
        return nullptr;
    if (level < 0 || index <= 0)
    {
        throwNativeException(env, "Debugger frame level and variable index must not be negative");
        return nullptr;
    }
    lua_State* thread = requireDebugThread(env, *instance, threadId);
    if (thread == nullptr)
        return nullptr;

    jobject result = nullptr;
    runAtPausedFrame(
        thread,
        [&](lua_State* state)
        {
            const int top = lua_gettop(state);
            std::string name;
            if (argument)
            {
                // lua_getargument reports no name. Only the declared parameters are guaranteed to sit
                // at the same index among the active locals, so an extra argument of a variadic
                // function stays unnamed instead of borrowing the name of an unrelated local.
                lua_Debug info{};
                if (lua_getinfo(state, level, "a", &info) != 0 && index <= static_cast<int>(info.nparams))
                {
                    if (const char* localName = lua_getlocal(state, level, index); localName != nullptr)
                        name = localName;
                    lua_settop(state, top);
                }
                if (lua_getargument(state, level, index) == 0)
                {
                    lua_settop(state, top);
                    return;
                }
            }
            else
            {
                const char* localName = lua_getlocal(state, level, index);
                if (localName == nullptr)
                {
                    lua_settop(state, top);
                    return;
                }
                name = localName;
            }

            ValueCodecContext context;
            jobject value = convertDebugValue(env, *instance, state, -1, context, 0);
            lua_settop(state, top);
            if (value == nullptr)
            {
                if (!env->ExceptionCheck())
                    throwNativeException(env, context.error.empty() ? "Failed to decode the debugger value" : context.error);
                return;
            }
            result = newNativeDebugVariable(env, name, value);
            env->DeleteLocalRef(value);
        }
    );
    return env->ExceptionCheck() ? nullptr : result;
}

/**
 * Pushes the value one debugger write carries onto the thread stack.
 *
 * A write takes a data value or a closure the pause retained. A coroutine has no push primitive in
 * the upstream API and an opaque reference has no value behind it, so the Java side refuses those
 * before the boundary.
 */
bool pushDebugWriteValue(JNIEnv* env, lua_State* state, NativeScriptInstance& instance, jobject value, ValueCodecContext& context)
{
    const JniSymbols* symbols = jniSymbols(env);
    if (symbols == nullptr || value == nullptr)
        return false;
    const jint kind = env->CallIntMethod(value, symbols->debugValueKind);
    if (env->ExceptionCheck())
        return false;
    if (kind == DEBUG_VALUE_DATA)
    {
        jobject data = env->CallObjectMethod(value, symbols->debugValueData);
        if (env->ExceptionCheck() || data == nullptr)
            return false;
        const bool pushed = pushNativeValue(env, state, data, context, 0);
        env->DeleteLocalRef(data);
        return pushed;
    }
    if (kind == DEBUG_VALUE_FUNCTION)
    {
        jobject function = env->CallObjectMethod(value, symbols->debugValueFunction);
        if (env->ExceptionCheck() || function == nullptr)
            return false;
        const jlong handle = env->CallLongMethod(function, symbols->debugFunctionHandle);
        env->DeleteLocalRef(function);
        if (env->ExceptionCheck())
            return false;
        const auto found = instance.debugState.functionRefs.find(handle);
        if (found == instance.debugState.functionRefs.end())
        {
            throwNativeException(env, "Debugger function handle is no longer valid");
            return false;
        }
        lua_getref(state, found->second);
        return true;
    }
    throwNativeException(env, "A debugger write takes a data value or a closure");
    return false;
}

jbyteArray debugSetLocalImpl(JNIEnv* env, jlong handle, jlong threadId, jint level, jint index, jobject value)
{
    NativeScriptInstance* instance = requireDebugInstance(env, handle, true);
    if (instance == nullptr)
        return nullptr;
    if (level < 0 || index <= 0)
    {
        throwNativeException(env, "Debugger frame level and variable index must not be negative");
        return nullptr;
    }
    if (value == nullptr)
    {
        throwNativeException(env, "A debugger variable value must not be null");
        return nullptr;
    }
    lua_State* thread = requireDebugThread(env, *instance, threadId);
    if (thread == nullptr)
        return nullptr;

    jbyteArray result = nullptr;
    runAtPausedFrame(
        thread,
        [&](lua_State* state)
        {
            const int top = lua_gettop(state);
            ValueCodecContext context;
            if (!pushDebugWriteValue(env, state, *instance, value, context))
            {
                lua_settop(state, top);
                if (!env->ExceptionCheck())
                    throwNativeException(env, context.error.empty() ? "Failed to decode the debugger value" : context.error);
                return;
            }
            const char* name = lua_setlocal(state, level, index);
            const bool stored = name != nullptr;
            const std::string nameText = stored ? std::string(name) : std::string();
            lua_settop(state, top);
            if (stored)
                result = newByteArray(env, nameText);
        }
    );
    return env->ExceptionCheck() ? nullptr : result;
}

jobject debugUpvalueImpl(JNIEnv* env, jlong handle, jlong functionHandle, jint index)
{
    NativeScriptInstance* instance = requireDebugInstance(env, handle, true);
    if (instance == nullptr)
        return nullptr;
    if (index <= 0)
    {
        throwNativeException(env, "Debugger upvalue index must be positive");
        return nullptr;
    }
    const auto function = instance->debugState.functionRefs.find(functionHandle);
    if (function == instance->debugState.functionRefs.end())
    {
        throwNativeException(env, "Debugger function handle is no longer valid");
        return nullptr;
    }

    lua_State* thread = instance->thread;
    const int top = lua_gettop(thread);
    lua_getref(thread, function->second);
    const char* name = lua_getupvalue(thread, -1, index);
    if (name == nullptr)
    {
        lua_settop(thread, top);
        return nullptr;
    }
    ValueCodecContext context;
    jobject value = convertDebugValue(env, *instance, thread, -1, context, 0);
    lua_settop(thread, top);
    if (value == nullptr)
    {
        if (!env->ExceptionCheck())
            throwNativeException(env, context.error.empty() ? "Failed to read a debugger value" : context.error);
        return nullptr;
    }
    jobject result = newNativeDebugVariable(env, name, value);
    env->DeleteLocalRef(value);
    return result;
}

jbyteArray debugSetUpvalueImpl(JNIEnv* env, jlong handle, jlong functionHandle, jint index, jobject value)
{
    NativeScriptInstance* instance = requireDebugInstance(env, handle, true);
    if (instance == nullptr)
        return nullptr;
    if (index <= 0)
    {
        throwNativeException(env, "Debugger upvalue index must be positive");
        return nullptr;
    }
    if (value == nullptr)
    {
        throwNativeException(env, "A debugger upvalue value must not be null");
        return nullptr;
    }
    const auto function = instance->debugState.functionRefs.find(functionHandle);
    if (function == instance->debugState.functionRefs.end())
    {
        throwNativeException(env, "Debugger function handle is no longer valid");
        return nullptr;
    }

    lua_State* thread = instance->thread;
    const int top = lua_gettop(thread);
    lua_getref(thread, function->second);
    ValueCodecContext context;
    if (!pushDebugWriteValue(env, thread, *instance, value, context))
    {
        lua_settop(thread, top);
        if (!env->ExceptionCheck())
            throwNativeException(env, context.error.empty() ? "Failed to decode the debugger value" : context.error);
        return nullptr;
    }
    const char* name = lua_setupvalue(thread, -2, index);
    const bool stored = name != nullptr;
    const std::string nameText = stored ? std::string(name) : std::string();
    lua_settop(thread, top);
    if (!stored || env->ExceptionCheck())
        return nullptr;
    return newByteArray(env, nameText);
}

jbyteArray debugTraceImpl(JNIEnv* env, jlong handle, jlong threadId)
{
    NativeScriptInstance* instance = requireDebugInstance(env, handle, true);
    if (instance == nullptr)
        return nullptr;
    lua_State* thread = requireDebugThread(env, *instance, threadId);
    if (thread == nullptr)
        return nullptr;

    std::string trace;
    runAtPausedFrame(
        thread,
        [&](lua_State* state)
        {
            const char* text = lua_debugtrace(state);
            if (text != nullptr)
                trace.assign(text);
        }
    );
    return newByteArray(env, trace);
}

jint debugBreakpointImpl(JNIEnv* env, jlong handle, jlong functionHandle, jint line, jboolean enabled)
{
    NativeScriptInstance* instance = requireDebugInstance(env, handle, true);
    if (instance == nullptr)
        return -1;
    if (line <= 0)
    {
        throwNativeException(env, "Breakpoint line must be positive");
        return -1;
    }
    const auto function = instance->debugState.functionRefs.find(functionHandle);
    if (function == instance->debugState.functionRefs.end())
    {
        throwNativeException(env, "Debugger function handle is no longer valid");
        return -1;
    }

    lua_State* thread = instance->thread;
    const int top = lua_gettop(thread);
    lua_getref(thread, function->second);
    if (!lua_isfunction(thread, -1) || lua_iscfunction(thread, -1))
    {
        lua_settop(thread, top);
        throwNativeException(env, "A function breakpoint requires a Luau function");
        return -1;
    }
    const int resolved = lua_breakpoint(thread, -1, line, enabled != 0);
    lua_settop(thread, top);
    return static_cast<jint>(resolved);
}

void debugSingleStepImpl(JNIEnv* env, jlong handle, jlong threadId, jboolean enabled)
{
    NativeScriptInstance* instance = requireDebugInstance(env, handle, true);
    if (instance == nullptr)
        return;
    lua_State* thread = requireDebugThread(env, *instance, threadId);
    if (thread == nullptr)
        return;
    lua_singlestep(thread, enabled != 0);
    if (enabled != 0)
        instance->debugState.singleStepThreads.insert(thread);
    else
        instance->debugState.singleStepThreads.erase(thread);
}

struct DebugHookCall
{
    JNIEnv* env = nullptr;
    jobject dispatch = nullptr;
};

void javaDebugHook(lua_State*, lua_Debug* debug)
{
    auto* call = debug == nullptr ? nullptr : static_cast<DebugHookCall*>(debug->userdata);
    if (call == nullptr || call->env == nullptr || call->dispatch == nullptr)
        return;
    const JniSymbols* symbols = jniSymbols(call->env);
    if (symbols == nullptr || symbols->runnableRun == nullptr)
        return;
    call->env->CallVoidMethod(call->dispatch, symbols->runnableRun);
    // A hook that throws must not leave the exception pending for the inner Luau calls the hook
    // wrapper performs after it returns.
    if (call->env->ExceptionCheck())
        call->env->ExceptionClear();
}

void debugCallHookImpl(JNIEnv* env, jlong handle, jlong threadId, jobject dispatch)
{
    NativeScriptInstance* instance = requireDebugInstance(env, handle, true);
    if (instance == nullptr)
        return;
    if (dispatch == nullptr)
    {
        throwNativeException(env, "A debug hook callback must not be null");
        return;
    }
    lua_State* thread = requireDebugThread(env, *instance, threadId);
    if (thread == nullptr)
        return;
    const int status = lua_status(thread);
    if (status != LUA_BREAK && status != LUA_YIELD)
    {
        throwNativeException(env, "A debug hook can only run on a suspended thread");
        return;
    }
    DebugHookCall call{env, dispatch};
    lua_callhook(thread, javaDebugHook, &call);
}

} // namespace
} // namespace leawind::luau

extern "C"
{
    JNIEXPORT jint JNICALL Java_io_github_leawind_luau_internal_jni_NativeBindings_abiVersion(JNIEnv*, jclass)
    {
        return LUAU_JNI_ABI_VERSION;
    }

    JNIEXPORT jstring JNICALL Java_io_github_leawind_luau_internal_jni_NativeBindings_luauVersion(JNIEnv* env, jclass)
    {
        return env->NewStringUTF(LUAU_UPSTREAM_VERSION);
    }

    JNIEXPORT jstring JNICALL Java_io_github_leawind_luau_internal_jni_NativeBindings_luauCommit(JNIEnv* env, jclass)
    {
        return env->NewStringUTF(LUAU_UPSTREAM_COMMIT);
    }

    jobject compileImpl(
        JNIEnv* env,
        jclass,
        jbyteArray chunkNameUtf8,
        jbyteArray sourceUtf8,
        jint optimizationLevel,
        jint debugLevel,
        jint typeInfoLevel,
        jint coverageLevel,
        jbyteArray vectorLibUtf8,
        jbyteArray vectorCtorUtf8,
        jbyteArray vectorTypeUtf8,
        jint vectorPrecision,
        jobjectArray mutableGlobalsUtf8,
        jobjectArray userdataTypesUtf8,
        jobjectArray librariesWithKnownMembersUtf8,
        jobject libraryMemberTypeCallbackObject,
        jobject libraryMemberConstantCallbackObject,
        jobjectArray disabledBuiltinsUtf8
    )
    {
        using namespace leawind::luau;

        const std::string chunk = getUtf8Bytes(env, chunkNameUtf8);
        const std::string source = getUtf8Bytes(env, sourceUtf8);
        if (env->ExceptionCheck())
            return nullptr;

        std::optional<std::string> vectorLib;
        std::optional<std::string> vectorCtor;
        std::optional<std::string> vectorType;
        CompileStringArray mutableGlobals;
        CompileStringArray userdataTypes;
        CompileStringArray librariesWithKnownMembers;
        CompileStringArray disabledBuiltins;
        if (!readOptionalUtf8(env, vectorLibUtf8, "vectorLib", vectorLib) || !readOptionalUtf8(env, vectorCtorUtf8, "vectorCtor", vectorCtor) ||
            !readOptionalUtf8(env, vectorTypeUtf8, "vectorType", vectorType) ||
            !readUtf8Strings(env, mutableGlobalsUtf8, "mutableGlobals", mutableGlobals) ||
            !readUtf8Strings(env, userdataTypesUtf8, "userdataTypes", userdataTypes) ||
            !readUtf8Strings(env, librariesWithKnownMembersUtf8, "librariesWithKnownMembers", librariesWithKnownMembers) ||
            !readUtf8Strings(env, disabledBuiltinsUtf8, "disabledBuiltins", disabledBuiltins))
            return nullptr;

        lua_CompileOptions options{};
        options.optimizationLevel = optimizationLevel;
        options.debugLevel = debugLevel;
        options.typeInfoLevel = typeInfoLevel;
        options.coverageLevel = coverageLevel;
        options.vectorLib = vectorLib ? vectorLib->c_str() : nullptr;
        options.vectorCtor = vectorCtor ? vectorCtor->c_str() : nullptr;
        options.vectorType = vectorType ? vectorType->c_str() : nullptr;
        options.vectorPrecision = vectorPrecision;
        options.mutableGlobals = mutableGlobals.data();
        options.userdataTypes = userdataTypes.data();
        options.librariesWithKnownMembers = librariesWithKnownMembers.data();
        options.libraryMemberTypeCb = libraryMemberTypeCallbackObject != nullptr ? &libraryMemberTypeCallback : nullptr;
        options.libraryMemberConstantCb = libraryMemberConstantCallbackObject != nullptr ? &libraryMemberConstantCallback : nullptr;
        options.disabledBuiltins = disabledBuiltins.data();

        CompileCallbackContext callbacks;
        callbacks.env = env;
        callbacks.typeCallback = libraryMemberTypeCallbackObject;
        callbacks.constantCallback = libraryMemberConstantCallbackObject;

        return compileSource(env, chunk, source, options, &callbacks);
    }

    /**
     * Runs the upstream analysis front end over the program the host hands in. The mode, solver,
     * lint, time limit and library selection all come from the caller, so this is the analysis
     * alone: it returns diagnostics and never compiles or executes anything.
     */
    jobjectArray typecheckImpl(
        JNIEnv* env,
        jclass,
        jbyteArray rootModuleNameUtf8,
        jobjectArray moduleNamesUtf8,
        jobjectArray sourcesUtf8,
        jobjectArray hostModuleNamesUtf8,
        jobjectArray hostModuleDeclarationsUtf8,
        jobjectArray globalNamesUtf8,
        jobjectArray globalTypeExprsUtf8,
        jint mode,
        jint solverMode,
        jboolean runLintChecks,
        jdouble moduleTimeLimitSeconds,
        jboolean applyInternalLimitScaling,
        jint libraryMask
    )
    {
        using namespace leawind::luau;

        if (mode < 0 || mode > 2 || solverMode < 0 || solverMode > 1 || moduleTimeLimitSeconds < 0.0 ||
            (static_cast<uint32_t>(libraryMask) & ~ALL_BUILTIN_LIBRARIES) != 0)
        {
            throwNativeException(env, "Native type check options are invalid");
            return nullptr;
        }

        const std::string rootModuleName = getUtf8Bytes(env, rootModuleNameUtf8);
        std::unordered_map<std::string, std::string> sources;
        std::vector<std::string> orderedNames;
        if (env->ExceptionCheck() || !readNamedByteArrays(env, moduleNamesUtf8, sourcesUtf8, sources, orderedNames))
            return nullptr;
        if (sources.find(rootModuleName) == sources.end())
        {
            throwNativeException(env, "Root module is not present in native source set");
            return nullptr;
        }

        std::vector<std::string> hostModuleNames;
        std::vector<std::string> hostModuleDeclarations;
        std::vector<std::string> globalNames;
        std::vector<std::string> globalTypeExprs;
        if (!readUtf8ArrayList(env, hostModuleNamesUtf8, "host module names", hostModuleNames) ||
            !readUtf8ArrayList(env, hostModuleDeclarationsUtf8, "host module declarations", hostModuleDeclarations) ||
            !readUtf8ArrayList(env, globalNamesUtf8, "global names", globalNames) ||
            !readUtf8ArrayList(env, globalTypeExprsUtf8, "global type expressions", globalTypeExprs))
            return nullptr;
        if (hostModuleNames.size() != hostModuleDeclarations.size())
        {
            throwNativeException(env, "Native host module name and declaration counts must match");
            return nullptr;
        }
        if (globalNames.size() != globalTypeExprs.size())
        {
            throwNativeException(env, "Native global name and type expression counts must match");
            return nullptr;
        }

        std::vector<std::vector<HostTypeAlias>> hostTypeAliases(hostModuleNames.size());
        for (size_t index = 0; index < hostModuleNames.size(); ++index)
        {
            if (!sources.emplace(hostModuleNames[index], hostModuleDeclarations[index]).second)
            {
                throwNativeException(env, "Native host and source modules must not share a name");
                return nullptr;
            }
            hostTypeAliases[index] = collectHostTypeAliases(hostModuleDeclarations[index], hostModuleNames[index]);
        }

        InMemorySourceResolver fileResolver(std::move(sources));
        ModeConfigResolver configResolver(static_cast<Luau::Mode>(mode));

        Luau::FrontendOptions options;
        options.retainFullTypeGraphs = false;
        options.runLintChecks = runLintChecks != JNI_FALSE;
        if (moduleTimeLimitSeconds > 0.0)
            options.moduleTimeLimitSec = moduleTimeLimitSeconds;
        options.applyInternalLimitScaling = applyInternalLimitScaling != JNI_FALSE;

        Luau::Frontend frontend(static_cast<Luau::SolverMode>(solverMode), &fileResolver, &configResolver, options);
        Luau::registerBuiltinGlobals(frontend, frontend.globals);

        // A VM opens only the libraries its configuration selects, so the environment the scripts
        // are checked against declares the same globals and no others.
        closeUnselectedLibraries(frontend.globals, static_cast<uint32_t>(libraryMask));

        std::vector<CompilationDiagnosticData> diagnostics;
        std::unordered_set<std::string> seen;

        // The contract's global types are declared before the script modules are checked, so every
        // module sees them; the values are pushed into each VM separately.
        if (!globalTypeExprs.empty() && !declareHostGlobals(frontend, hostTypeAliases, globalNames, globalTypeExprs, diagnostics))
            return newCompilationDiagnosticArray(env, diagnostics);

        Luau::freeze(frontend.globals.globalTypes);

        std::vector<std::string> namesToCheck;
        namesToCheck.reserve(orderedNames.size());
        namesToCheck.push_back(rootModuleName);
        for (const std::string& moduleName : orderedNames)
        {
            if (moduleName != rootModuleName)
                namesToCheck.push_back(moduleName);
        }

        for (const std::string& checkedName : namesToCheck)
        {
            Luau::CheckResult checkResult = frontend.check(checkedName);
            const std::string humanReadableName = fileResolver.getHumanReadableModuleName(checkedName);

            for (const Luau::TypeError& error : checkResult.errors)
            {
                const bool syntax = Luau::get<Luau::SyntaxError>(error) != nullptr;
                addCompilationDiagnostic(
                    diagnostics,
                    seen,
                    locationDiagnostic(
                        syntax ? DIAGNOSTIC_PARSE : DIAGNOSTIC_TYPE,
                        DIAGNOSTIC_ERROR,
                        syntax ? "SyntaxError" : "TypeError",
                        error.moduleName.empty() ? checkedName : error.moduleName,
                        Luau::toString(error, Luau::TypeErrorToStringOptions{&fileResolver}),
                        error.location
                    )
                );
            }

            for (const Luau::LintWarning& warning : checkResult.lintResult.errors)
                addCompilationDiagnostic(diagnostics, seen, lintDiagnostic(DIAGNOSTIC_ERROR, humanReadableName, warning));
            for (const Luau::LintWarning& warning : checkResult.lintResult.warnings)
                addCompilationDiagnostic(diagnostics, seen, lintDiagnostic(DIAGNOSTIC_WARNING, humanReadableName, warning));

            for (const Luau::ModuleName& timedOutModule : checkResult.timeoutHits)
            {
                CompilationDiagnosticData diagnostic;
                diagnostic.stage = DIAGNOSTIC_TIMEOUT;
                diagnostic.severity = DIAGNOSTIC_ERROR;
                diagnostic.moduleName = timedOutModule;
                diagnostic.message = "Type checking of module '" + timedOutModule + "' did not finish within the configured time limit";
                addCompilationDiagnostic(diagnostics, seen, std::move(diagnostic));
            }
        }

        return newCompilationDiagnosticArray(env, diagnostics);
    }

    jobject executeImpl(
        JNIEnv* env,
        jclass,
        jbyteArray rootModuleNameUtf8,
        jobjectArray moduleNamesUtf8,
        jobjectArray bytecodeArrays,
        jobject hostRegistry,
        jobject hostContext,
        jlong maxRuntimeNanos,
        jlong maxInterruptChecks,
        jlong maxHostCalls,
        jlong maxHostOutputBytes,
        jlong maxMemoryBytes,
        jint libraryMask
    )
    {
        using namespace leawind::luau;

        const std::string rootModuleName = getUtf8Bytes(env, rootModuleNameUtf8);
        std::unordered_map<std::string, std::string> moduleBytecodes;
        std::vector<std::string> orderedNames;
        if (env->ExceptionCheck() || !readNamedByteArrays(env, moduleNamesUtf8, bytecodeArrays, moduleBytecodes, orderedNames))
            return nullptr;
        if (moduleBytecodes.find(rootModuleName) == moduleBytecodes.end())
        {
            throwNativeException(env, "Root module is not present in native bytecode set");
            return nullptr;
        }
        if (hostRegistry == nullptr || hostContext == nullptr)
        {
            throwNativeException(env, "Native host registry and call context must not be null");
            return nullptr;
        }
        if (maxRuntimeNanos <= 0 || maxInterruptChecks <= 0 || maxHostCalls < 0 || maxHostOutputBytes < 0 || maxMemoryBytes <= 0)
        {
            throwNativeException(env, "Native execution limits are invalid");
            return nullptr;
        }
        if ((static_cast<uint32_t>(libraryMask) & ~ALL_BUILTIN_LIBRARIES) != 0)
        {
            throwNativeException(env, "Native standard library selection is invalid");
            return nullptr;
        }

        auto instance = std::make_unique<NativeScriptInstance>(
            env,
            rootModuleName,
            std::move(moduleBytecodes),
            hostRegistry,
            nullptr,
            nullptr,
            static_cast<size_t>(maxMemoryBytes),
            nullptr,
            static_cast<uint32_t>(libraryMask),
            /* sandboxed */ true,
            /* hostTablesReadonly */ true,
            /* requireGlobal */ true,
            nullptr,
            nullptr,
            nullptr,
            nullptr
        );
        if (env->ExceptionCheck())
            return nullptr;
        if (!instance->valid())
        {
            if (instance->context.exceededLimit != EXECUTION_MEMORY_LIMIT)
            {
                throwNativeException(
                    env, instance->creationError.empty() ? "Failed to create a Luau VM for the compiled program" : instance->creationError
                );
                return nullptr;
            }
            // lua_newstate returns no state and no error object when the allocator refuses; the
            // upstream failure is the fixed "not enough memory" text.
            return newNativeExecutionResult(env, EXECUTION_MEMORY_LIMIT, nullptr, "not enough memory", 0, instance->context);
        }
        // This VM is closed the moment the call returns, so a handle it produced could never be used.
        instance->allowReferences = false;

        const auto rootBytecode = instance->moduleBytecodes.find(instance->rootModuleName);
        instance->loadingModules.insert(instance->rootModuleName);
        instance->activeOperation = ActiveOperation::Execute;
        instance->currentHostContext = hostContext;
        jobject result = executeChunk(
            env,
            *instance,
            instance->rootModuleName,
            rootBytecode->second,
            static_cast<uint64_t>(maxRuntimeNanos),
            static_cast<uint64_t>(maxInterruptChecks),
            static_cast<uint64_t>(maxHostCalls),
            static_cast<uint64_t>(maxHostOutputBytes)
        );
        instance->currentHostContext = nullptr;
        instance->loadingModules.erase(instance->rootModuleName);
        instance->activeOperation = ActiveOperation::None;
        return result;
    }

    jlong createInstanceImpl(
        JNIEnv* env,
        jbyteArray rootModuleNameUtf8,
        jobjectArray moduleNamesUtf8,
        jobjectArray bytecodeArrays,
        jobject hostRegistry,
        jobjectArray globalNamesUtf8,
        jobjectArray globalValues,
        jlong maxMemoryBytes,
        jobject hostCallbacks,
        jint libraryMask,
        jboolean sandboxed,
        jboolean hostTablesReadonly,
        jboolean requireGlobal,
        jobject requireLoader,
        jobjectArray extensionLibraryNamesUtf8,
        jobjectArray extensionKeysUtf8,
        jobjectArray extensionValues
    )
    {
        using namespace leawind::luau;

        const std::string rootModuleName = getUtf8Bytes(env, rootModuleNameUtf8);
        std::unordered_map<std::string, std::string> moduleBytecodes;
        std::vector<std::string> orderedNames;
        if (env->ExceptionCheck() || !readNamedByteArrays(env, moduleNamesUtf8, bytecodeArrays, moduleBytecodes, orderedNames))
            return 0;
        if (moduleBytecodes.find(rootModuleName) == moduleBytecodes.end())
        {
            throwNativeException(env, "Root module is not present in native bytecode set");
            return 0;
        }
        if (hostRegistry == nullptr)
        {
            throwNativeException(env, "Native host registry must not be null");
            return 0;
        }
        if (maxMemoryBytes <= 0)
        {
            throwNativeException(env, "Native instance memory limit must be positive");
            return 0;
        }
        if ((static_cast<uint32_t>(libraryMask) & ~ALL_BUILTIN_LIBRARIES) != 0)
        {
            throwNativeException(env, "Native standard library selection is invalid");
            return 0;
        }

        auto instance = std::make_unique<NativeScriptInstance>(
            env,
            rootModuleName,
            std::move(moduleBytecodes),
            hostRegistry,
            globalNamesUtf8,
            globalValues,
            static_cast<size_t>(maxMemoryBytes),
            hostCallbacks,
            static_cast<uint32_t>(libraryMask),
            sandboxed != JNI_FALSE,
            hostTablesReadonly != JNI_FALSE,
            requireGlobal != JNI_FALSE,
            requireLoader,
            extensionLibraryNamesUtf8,
            extensionKeysUtf8,
            extensionValues
        );
        if (env->ExceptionCheck())
            return 0;
        if (!instance->valid())
        {
            throwNativeException(
                env, instance->creationError.empty() ? "Failed to create a Luau VM within its memory limit" : instance->creationError
            );
            return 0;
        }
        return static_cast<jlong>(reinterpret_cast<intptr_t>(instance.release()));
    }

    jobject executeInstanceImpl(
        JNIEnv* env,
        jlong handle,
        jobject hostContext,
        jlong maxRuntimeNanos,
        jlong maxInterruptChecks,
        jlong maxHostCalls,
        jlong maxHostOutputBytes
    )
    {
        using namespace leawind::luau;

        auto* instance = reinterpret_cast<NativeScriptInstance*>(static_cast<intptr_t>(handle));
        if (instance == nullptr)
        {
            throwNativeException(env, "Script instance handle is null");
            return nullptr;
        }
        if (instance->faulted || invocationSuspended(*instance))
        {
            throwNativeException(env, "Script instance cannot execute in its current state");
            return nullptr;
        }
        if (hostContext == nullptr)
        {
            throwNativeException(env, "Native host call context must not be null");
            return nullptr;
        }
        if (maxRuntimeNanos <= 0 || maxInterruptChecks <= 0 || maxHostCalls < 0 || maxHostOutputBytes < 0)
        {
            throwNativeException(env, "Native execution limits are invalid");
            return nullptr;
        }

        lua_resetthread(instance->thread);
        lua_setsafeenv(instance->thread, LUA_GLOBALSINDEX, false);
        const auto rootBytecode = instance->moduleBytecodes.find(instance->rootModuleName);
        instance->loadingModules.insert(instance->rootModuleName);
        instance->activeOperation = ActiveOperation::Execute;
        instance->currentHostContext = hostContext;
        jobject result = executeChunk(
            env,
            *instance,
            instance->rootModuleName,
            rootBytecode->second,
            static_cast<uint64_t>(maxRuntimeNanos),
            static_cast<uint64_t>(maxInterruptChecks),
            static_cast<uint64_t>(maxHostCalls),
            static_cast<uint64_t>(maxHostOutputBytes)
        );
        instance->currentHostContext = nullptr;
        if (!executionSuspended(instance->context.lastStatus))
        {
            instance->loadingModules.erase(instance->rootModuleName);
            instance->activeOperation = ActiveOperation::None;
        }
        if (result == nullptr)
            instance->faulted = true;
        return result;
    }

    jobject initializeInstanceImpl(
        JNIEnv* env,
        jlong handle,
        jobject hostContext,
        jlong maxRuntimeNanos,
        jlong maxInterruptChecks,
        jlong maxHostCalls,
        jlong maxHostOutputBytes
    )
    {
        using namespace leawind::luau;

        auto* instance = reinterpret_cast<NativeScriptInstance*>(static_cast<intptr_t>(handle));
        if (instance == nullptr || instance->faulted || invocationSuspended(*instance))
        {
            throwNativeException(env, "Script instance cannot be initialized in its current state");
            return nullptr;
        }
        if (hostContext == nullptr)
        {
            throwNativeException(env, "Native host call context must not be null");
            return nullptr;
        }
        if (maxRuntimeNanos <= 0 || maxInterruptChecks <= 0 || maxHostCalls < 0 || maxHostOutputBytes < 0)
        {
            throwNativeException(env, "Native execution limits are invalid");
            return nullptr;
        }

        lua_resetthread(instance->thread);
        lua_setsafeenv(instance->thread, LUA_GLOBALSINDEX, false);
        const auto rootBytecode = instance->moduleBytecodes.find(instance->rootModuleName);
        instance->loadingModules.insert(instance->rootModuleName);
        instance->activeOperation = ActiveOperation::Initialize;
        instance->currentHostContext = hostContext;
        jobject result = executeChunk(
            env,
            *instance,
            instance->rootModuleName,
            rootBytecode->second,
            static_cast<uint64_t>(maxRuntimeNanos),
            static_cast<uint64_t>(maxInterruptChecks),
            static_cast<uint64_t>(maxHostCalls),
            static_cast<uint64_t>(maxHostOutputBytes),
            1
        );
        instance->currentHostContext = nullptr;
        if (!executionSuspended(instance->context.lastStatus))
        {
            instance->loadingModules.erase(instance->rootModuleName);
            instance->activeOperation = ActiveOperation::None;
        }
        if (result == nullptr)
            instance->faulted = true;
        return result;
    }

    namespace leawind::luau
    {
    /** Pushes the arguments of one host-driven call above the callable already on the stack. */
    bool pushCallArguments(JNIEnv* env, NativeScriptInstance* instance, jobjectArray arguments, ValueCodecContext& context)
    {
        const jsize argumentCount = env->GetArrayLength(arguments);
        for (jsize index = 0; index < argumentCount; ++index)
        {
            jobject argument = env->GetObjectArrayElement(arguments, index);
            if (argument == nullptr || !pushNativeValue(env, instance->thread, argument, context, 0))
            {
                if (argument != nullptr)
                    env->DeleteLocalRef(argument);
                return false;
            }
            env->DeleteLocalRef(argument);
        }
        return true;
    }

    /** Resumes the instance thread over the callable and arguments already on its stack. */
    jobject resumeCall(JNIEnv* env, NativeScriptInstance* instance, int argumentCount, jobject hostContext, ActiveOperation operation)
    {
        ExecutionContext& context = instance->context;
        instance->activeOperation = operation;
        instance->currentHostContext = hostContext;
        startExecutionSegment(instance->thread, context);
        const int executionStatus = lua_resume(instance->thread, nullptr, argumentCount);
        finishExecutionSegment(instance->thread, context);
        instance->currentHostContext = nullptr;
        jobject result = finishExecution(env, *instance, executionStatus, -1, false);
        if (!executionSuspended(context.lastStatus))
            instance->activeOperation = ActiveOperation::None;
        if (result == nullptr)
            instance->faulted = true;
        return result;
    }

    /** Whether the value can be called: a function, or a table whose metatable holds __call. */
    bool callableValue(lua_State* state, int index)
    {
        const int absoluteIndex = lua_absindex(state, index);
        if (lua_type(state, absoluteIndex) == LUA_TFUNCTION)
            return true;
        if (lua_type(state, absoluteIndex) != LUA_TTABLE)
            return false;
        if (!lua_getmetatable(state, absoluteIndex))
            return false;
        lua_pushliteral(state, "__call");
        lua_rawget(state, -2);
        const bool callable = lua_type(state, -1) == LUA_TFUNCTION;
        lua_pop(state, 2);
        return callable;
    }

    /** Checks the entry conditions every host-driven call shares. */
    bool requireCallableInstance(
        JNIEnv* env,
        NativeScriptInstance* instance,
        jobject hostContext,
        jlong maxRuntimeNanos,
        jlong maxInterruptChecks,
        jlong maxHostCalls,
        jlong maxHostOutputBytes
    )
    {
        if (instance == nullptr || instance->faulted || invocationSuspended(*instance))
        {
            throwNativeException(env, "Script instance cannot call values in its current state");
            return false;
        }
        if (hostContext == nullptr)
        {
            throwNativeException(env, "Native host call context must not be null");
            return false;
        }
        if (maxRuntimeNanos <= 0 || maxInterruptChecks <= 0 || maxHostCalls < 0 || maxHostOutputBytes < 0)
        {
            throwNativeException(env, "Native execution limits are invalid");
            return false;
        }
        return true;
    }

    jobject callImpl(
        JNIEnv* env,
        jlong handle,
        jobject callable,
        jobjectArray arguments,
        jobject hostContext,
        jlong maxRuntimeNanos,
        jlong maxInterruptChecks,
        jlong maxHostCalls,
        jlong maxHostOutputBytes
    )
    {
        using namespace leawind::luau;

        auto* instance = reinterpret_cast<NativeScriptInstance*>(static_cast<intptr_t>(handle));
        if (!requireCallableInstance(env, instance, hostContext, maxRuntimeNanos, maxInterruptChecks, maxHostCalls, maxHostOutputBytes))
            return nullptr;
        if (callable == nullptr || arguments == nullptr)
        {
            throwNativeException(env, "Native call values must not be null");
            return nullptr;
        }

        ExecutionContext& context = instance->context;
        prepareExecution(
            context,
            static_cast<uint64_t>(maxRuntimeNanos),
            static_cast<uint64_t>(maxInterruptChecks),
            static_cast<uint64_t>(maxHostCalls),
            static_cast<uint64_t>(maxHostOutputBytes)
        );
        lua_resetthread(instance->thread);
        lua_setsafeenv(instance->thread, LUA_GLOBALSINDEX, false);

        ValueCodecContext valueContext;
        if (!pushNativeValue(env, instance->thread, callable, valueContext, 0))
        {
            if (env->ExceptionCheck())
                return nullptr;
            throwNativeException(env, valueContext.error.empty() ? "Failed to push the value to call" : valueContext.error);
            return nullptr;
        }
        if (!pushCallArguments(env, instance, arguments, valueContext))
        {
            if (env->ExceptionCheck())
                return nullptr;
            throwNativeException(env, valueContext.error.empty() ? "Failed to decode Java arguments" : valueContext.error);
            return nullptr;
        }
        return resumeCall(env, instance, static_cast<int>(env->GetArrayLength(arguments)), hostContext, ActiveOperation::Call);
    }

    jobject callExportImpl(
        JNIEnv* env,
        jlong handle,
        jbyteArray exportNameUtf8,
        jobjectArray arguments,
        jobject hostContext,
        jlong maxRuntimeNanos,
        jlong maxInterruptChecks,
        jlong maxHostCalls,
        jlong maxHostOutputBytes
    )
    {
        using namespace leawind::luau;

        auto* instance = reinterpret_cast<NativeScriptInstance*>(static_cast<intptr_t>(handle));
        if (instance == nullptr || !instance->valid() || !instance->initialized)
        {
            throwNativeException(env, "Script instance has no export table to call through");
            return nullptr;
        }
        if (!requireCallableInstance(env, instance, hostContext, maxRuntimeNanos, maxInterruptChecks, maxHostCalls, maxHostOutputBytes))
            return nullptr;
        if (exportNameUtf8 == nullptr || arguments == nullptr)
        {
            throwNativeException(env, "Native export call values must not be null");
            return nullptr;
        }

        const std::string exportName = getUtf8Bytes(env, exportNameUtf8);
        if (env->ExceptionCheck())
            return nullptr;

        ExecutionContext& context = instance->context;
        prepareExecution(
            context,
            static_cast<uint64_t>(maxRuntimeNanos),
            static_cast<uint64_t>(maxInterruptChecks),
            static_cast<uint64_t>(maxHostCalls),
            static_cast<uint64_t>(maxHostOutputBytes)
        );
        lua_resetthread(instance->thread);
        lua_setsafeenv(instance->thread, LUA_GLOBALSINDEX, false);
        // The stored export table is a table, so this is lua_getfield followed by a call of whatever
        // the field holds: a missing field reaches the call as nil, and a table with __call works.
        lua_getref(instance->thread, instance->exportsRef);
        lua_getfield(instance->thread, -1, exportName.c_str());
        lua_remove(instance->thread, -2);
        if (!callableValue(instance->thread, -1))
        {
            // A name the export table does not carry is a host mistake, not a broken VM: upstream
            // keeps the state usable after a lookup that yields nothing.
            instance->context.lastStatus = EXECUTION_RUNTIME_FAILED;
            jobject result = newNativeExecutionResult(
                env, EXECUTION_RUNTIME_FAILED, nullptr, "Export is missing or is not a function: " + exportName, 0, instance->context
            );
            settleFailedExecution(*instance);
            return result;
        }

        ValueCodecContext valueContext;
        if (!pushCallArguments(env, instance, arguments, valueContext))
        {
            if (env->ExceptionCheck())
                return nullptr;
            throwNativeException(env, valueContext.error.empty() ? "Failed to decode Java arguments" : valueContext.error);
            return nullptr;
        }
        return resumeCall(env, instance, static_cast<int>(env->GetArrayLength(arguments)), hostContext, ActiveOperation::InvokeExport);
    }

    /**
     * Calls one function handle on the thread of the host call that is running.
     *
     * <p>This is the upstream lua_pcall: the closure and its arguments go on the stack of that state,
     * the call is protected, and the results or the raised value come back to the host function that
     * asked for it.
     */
    jobject invokeReferenceImpl(JNIEnv* env, jlong handle, jlong referenceId, jobjectArray arguments)
    {
        using namespace leawind::luau;

        auto* instance = reinterpret_cast<NativeScriptInstance*>(static_cast<intptr_t>(handle));
        if (instance == nullptr || instance->faulted)
        {
            throwNativeException(env, "Script instance cannot invoke a function handle in its current state");
            return nullptr;
        }
        lua_State* state = instance->activeCallState;
        if (state == nullptr)
        {
            throwNativeException(env, "A Luau function handle can only be invoked from inside a host call");
            return nullptr;
        }
        if (arguments == nullptr)
        {
            throwNativeException(env, "Native function handle arguments must not be null");
            return nullptr;
        }
        if (!instance->pushReference(state, referenceId))
        {
            throwNativeException(env, "A Luau handle does not belong to this script instance");
            return nullptr;
        }

        const int functionIndex = lua_gettop(state);
        ValueCodecContext valueContext;
        valueContext.allowReferences = instance->allowReferences;
        const jsize argumentCount = env->GetArrayLength(arguments);
        for (jsize index = 0; index < argumentCount; ++index)
        {
            jobject argument = env->GetObjectArrayElement(arguments, index);
            if (argument == nullptr || !pushNativeValue(env, state, argument, valueContext, 0))
            {
                if (argument != nullptr)
                    env->DeleteLocalRef(argument);
                lua_pop(state, 1);
                if (env->ExceptionCheck())
                    return nullptr;
                throwNativeException(env, valueContext.error.empty() ? "Failed to decode Java arguments" : valueContext.error);
                return nullptr;
            }
            env->DeleteLocalRef(argument);
        }

        const int status = lua_pcall(state, static_cast<int>(argumentCount), LUA_MULTRET, 0);
        if (status != LUA_OK)
        {
            const int errorType = lua_type(state, -1);
            size_t messageLength = 0;
            const char* messageText = errorType == LUA_TSTRING ? lua_tolstring(state, -1, &messageLength) : nullptr;
            const std::string message = errorType == LUA_TSTRING ? std::string(messageText == nullptr ? "" : messageText, messageLength)
                                                                 : std::string("Luau error of type ") + lua_typename(state, errorType);
            jobject errorValue = convertValue(env, state, -1, valueContext, 0);
            lua_pop(state, 1);
            if (errorValue == nullptr && env->ExceptionCheck())
                return nullptr;
            jobject result = newNativeHostCallResult(env, 1, nullptr, message, errorValue);
            if (errorValue != nullptr)
                env->DeleteLocalRef(errorValue);
            return result;
        }

        // lua_pcall pops the closure together with its arguments, so the results start where the
        // closure was.
        const int resultCount = lua_gettop(state) - functionIndex + 1;
        jobjectArray values = newNativeValueArrayFrom(env, state, functionIndex, resultCount, valueContext);
        lua_pop(state, resultCount);
        if (values == nullptr)
        {
            if (env->ExceptionCheck())
                return nullptr;
            throwNativeException(env, valueContext.error.empty() ? "Failed to encode Luau return values" : valueContext.error);
            return nullptr;
        }
        jobject result = newNativeHostCallResult(env, 0, values, {});
        env->DeleteLocalRef(values);
        return result;
    }

    void releaseReferenceImpl(jlong handle, jlong referenceId)
    {
        using namespace leawind::luau;

        auto* instance = reinterpret_cast<NativeScriptInstance*>(static_cast<intptr_t>(handle));
        if (instance == nullptr)
            return;
        instance->releaseReference(referenceId);
    }
    /** The state a table handle may be read or written on. */
    lua_State* referenceState(NativeScriptInstance* instance, JNIEnv* env)
    {
        if (instance->activeCallState != nullptr)
            return instance->activeCallState;
        if (instance->thread == nullptr || instance->activeOperation != ActiveOperation::None || instance->paused ||
            lua_status(instance->thread) == LUA_YIELD)
        {
            throwNativeException(env, "A Luau table handle can be used only while its instance is idle or inside a host call");
            return nullptr;
        }
        return instance->thread;
    }

    /** Runs lua_rawset for one handle write, so a read-only table reports an error instead of unwinding. */
    int rawSetEntry(lua_State* state)
    {
        lua_rawset(state, 1);
        return 0;
    }

    jobject referenceGetImpl(JNIEnv* env, jlong handle, jlong referenceId, jobject key)
    {
        using namespace leawind::luau;

        auto* instance = reinterpret_cast<NativeScriptInstance*>(static_cast<intptr_t>(handle));
        if (instance == nullptr || instance->faulted)
        {
            throwNativeException(env, "Script instance cannot read a table handle in its current state");
            return nullptr;
        }
        if (key == nullptr)
        {
            throwNativeException(env, "Native table handle key must not be null");
            return nullptr;
        }
        lua_State* state = referenceState(instance, env);
        if (state == nullptr)
            return nullptr;
        if (!instance->pushReference(state, referenceId))
        {
            throwNativeException(env, "A Luau handle does not belong to this script instance");
            return nullptr;
        }
        const int tableIndex = lua_gettop(state);
        ValueCodecContext context;
        if (!pushNativeValue(env, state, key, context, 0))
        {
            lua_pop(state, 1);
            if (env->ExceptionCheck())
                return nullptr;
            throwNativeException(env, context.error.empty() ? "Failed to push a table key" : context.error);
            return nullptr;
        }
        lua_rawget(state, tableIndex);
        jobject result = convertValue(env, state, -1, context, 0);
        lua_pop(state, 2);
        if (result == nullptr)
        {
            if (env->ExceptionCheck())
                return nullptr;
            throwNativeException(env, context.error.empty() ? "Failed to encode a table value" : context.error);
            return nullptr;
        }
        return result;
    }

    void referenceSetImpl(JNIEnv* env, jlong handle, jlong referenceId, jobject key, jobject value)
    {
        using namespace leawind::luau;

        auto* instance = reinterpret_cast<NativeScriptInstance*>(static_cast<intptr_t>(handle));
        if (instance == nullptr || instance->faulted)
        {
            throwNativeException(env, "Script instance cannot write a table handle in its current state");
            return;
        }
        if (key == nullptr || value == nullptr)
        {
            throwNativeException(env, "Native table handle key and value must not be null");
            return;
        }
        lua_State* state = referenceState(instance, env);
        if (state == nullptr)
            return;
        if (!instance->pushReference(state, referenceId))
        {
            throwNativeException(env, "A Luau handle does not belong to this script instance");
            return;
        }
        const int tableIndex = lua_gettop(state);
        ValueCodecContext context;
        if (!pushNativeValue(env, state, key, context, 0) || !pushNativeValue(env, state, value, context, 0))
        {
            lua_settop(state, tableIndex - 1);
            if (env->ExceptionCheck())
                return;
            throwNativeException(env, context.error.empty() ? "Failed to push a table entry" : context.error);
            return;
        }

        // lua_rawset raises a Lua error on a read-only table, so the write runs protected: the host
        // sees the VM's own answer instead of an unwound native frame.
        lua_pushcfunction(state, rawSetEntry, "rawset");
        lua_pushvalue(state, tableIndex);
        lua_pushvalue(state, tableIndex + 1);
        lua_pushvalue(state, tableIndex + 2);
        const int status = lua_pcall(state, 3, 0, 0);
        if (status != LUA_OK)
        {
            size_t length = 0;
            const char* message = lua_tolstring(state, -1, &length);
            const std::string text(message == nullptr ? "Luau table write failed" : std::string(message, length));
            lua_settop(state, tableIndex - 1);
            throwNativeException(env, text);
            return;
        }
        lua_settop(state, tableIndex - 1);
    }

    jint referenceLengthImpl(JNIEnv* env, jlong handle, jlong referenceId)
    {
        using namespace leawind::luau;

        auto* instance = reinterpret_cast<NativeScriptInstance*>(static_cast<intptr_t>(handle));
        if (instance == nullptr || instance->faulted)
        {
            throwNativeException(env, "Script instance cannot read a table handle in its current state");
            return -1;
        }
        lua_State* state = referenceState(instance, env);
        if (state == nullptr)
            return -1;
        if (!instance->pushReference(state, referenceId))
        {
            throwNativeException(env, "A Luau handle does not belong to this script instance");
            return -1;
        }
        const int length = lua_objlen(state, -1);
        lua_pop(state, 1);
        return length;
    }

    jobject referenceEntriesImpl(JNIEnv* env, jlong handle, jlong referenceId)
    {
        using namespace leawind::luau;

        auto* instance = reinterpret_cast<NativeScriptInstance*>(static_cast<intptr_t>(handle));
        if (instance == nullptr || instance->faulted)
        {
            throwNativeException(env, "Script instance cannot read a table handle in its current state");
            return nullptr;
        }
        lua_State* state = referenceState(instance, env);
        if (state == nullptr)
            return nullptr;
        if (!instance->pushReference(state, referenceId))
        {
            throwNativeException(env, "A Luau handle does not belong to this script instance");
            return nullptr;
        }
        // The data view copies the entries and breaks a cycle with a nested handle.
        ValueCodecContext context;
        context.forceDataTables = true;
        jobject result = convertValue(env, state, -1, context, 0);
        lua_pop(state, 1);
        if (result == nullptr)
        {
            if (env->ExceptionCheck())
                return nullptr;
            throwNativeException(env, context.error.empty() ? "Failed to encode a table handle" : context.error);
            return nullptr;
        }
        return result;
    }
    /** Pushes a buffer handle and reports its bytes, the upstream lua_tobuffer. */
    jbyteArray bufferBytesImpl(JNIEnv* env, jlong handle, jlong referenceId)
    {
        using namespace leawind::luau;

        auto* instance = reinterpret_cast<NativeScriptInstance*>(static_cast<intptr_t>(handle));
        if (instance == nullptr || instance->faulted)
        {
            throwNativeException(env, "Script instance cannot read a buffer handle in its current state");
            return nullptr;
        }
        lua_State* state = referenceState(instance, env);
        if (state == nullptr)
            return nullptr;
        if (!instance->pushReference(state, referenceId))
        {
            throwNativeException(env, "A Luau handle does not belong to this script instance");
            return nullptr;
        }
        size_t length = 0;
        const auto* bytes = static_cast<const char*>(lua_tobuffer(state, -1, &length));
        jbyteArray result = bytes == nullptr ? nullptr : newByteArray(env, std::string_view(bytes, length));
        lua_pop(state, 1);
        if (result == nullptr)
        {
            throwNativeException(env, "A buffer handle must name a Luau buffer");
            return nullptr;
        }
        return result;
    }

    /** Writes bytes into a buffer handle in place, through the pointer lua_tobuffer returns. */
    void bufferWriteImpl(JNIEnv* env, jlong handle, jlong referenceId, jint offset, jbyteArray source)
    {
        using namespace leawind::luau;

        auto* instance = reinterpret_cast<NativeScriptInstance*>(static_cast<intptr_t>(handle));
        if (instance == nullptr || instance->faulted)
        {
            throwNativeException(env, "Script instance cannot write a buffer handle in its current state");
            return;
        }
        if (source == nullptr)
        {
            throwNativeException(env, "Native buffer bytes must not be null");
            return;
        }
        lua_State* state = referenceState(instance, env);
        if (state == nullptr)
            return;
        if (!instance->pushReference(state, referenceId))
        {
            throwNativeException(env, "A Luau handle does not belong to this script instance");
            return;
        }
        size_t length = 0;
        auto* bytes = static_cast<char*>(lua_tobuffer(state, -1, &length));
        if (bytes == nullptr)
        {
            lua_pop(state, 1);
            throwNativeException(env, "A buffer handle must name a Luau buffer");
            return;
        }
        const std::string payload = getUtf8Bytes(env, source);
        if (env->ExceptionCheck())
        {
            lua_pop(state, 1);
            return;
        }
        if (offset < 0 || static_cast<size_t>(offset) > length || payload.size() > length - static_cast<size_t>(offset))
        {
            lua_pop(state, 1);
            throwNativeException(env, "A buffer write must stay inside the buffer");
            return;
        }
        if (!payload.empty())
            std::memcpy(bytes + offset, payload.data(), payload.size());
        lua_pop(state, 1);
    }

    /**
     * The thread state a global read or write runs on.
     *
     * <p>The instance thread carries the environment the root chunk runs in, so a name the script
     * wrote and a name the host writes are the same slot. A suspended invocation keeps its frames on
     * that thread, so only an idle instance can serve the call.
     */
    lua_State* globalState(NativeScriptInstance* instance, JNIEnv* env)
    {
        if (instance->thread == nullptr || instance->activeOperation != ActiveOperation::None || instance->paused ||
            lua_status(instance->thread) == LUA_YIELD)
        {
            throwNativeException(env, "A Luau global can be read or written only while the instance is idle");
            return nullptr;
        }
        return instance->thread;
    }

    /** Reads one global with the upstream lua_getglobal. */
    jobject getGlobalImpl(JNIEnv* env, jlong handle, jbyteArray nameUtf8)
    {
        using namespace leawind::luau;

        auto* instance = reinterpret_cast<NativeScriptInstance*>(static_cast<intptr_t>(handle));
        if (instance == nullptr || instance->faulted)
        {
            throwNativeException(env, "Script instance cannot read a global in its current state");
            return nullptr;
        }
        if (nameUtf8 == nullptr)
        {
            throwNativeException(env, "Native global name must not be null");
            return nullptr;
        }
        const std::string name = getUtf8Bytes(env, nameUtf8);
        if (env->ExceptionCheck())
            return nullptr;
        if (name.find('\0') != std::string::npos)
        {
            throwNativeException(env, "Native global name must not contain NUL");
            return nullptr;
        }
        lua_State* state = globalState(instance, env);
        if (state == nullptr)
            return nullptr;

        lua_getglobal(state, name.c_str());
        ValueCodecContext context;
        context.allowReferences = instance->allowReferences;
        jobject value = convertValue(env, state, -1, context, 0);
        lua_pop(state, 1);
        if (value == nullptr)
        {
            if (env->ExceptionCheck())
                return nullptr;
            throwNativeException(env, context.error.empty() ? "Failed to encode a Luau global" : context.error);
            return nullptr;
        }
        return value;
    }

    /** Writes one global with the upstream lua_setglobal. */
    void setGlobalImpl(JNIEnv* env, jlong handle, jbyteArray nameUtf8, jobject value)
    {
        using namespace leawind::luau;

        auto* instance = reinterpret_cast<NativeScriptInstance*>(static_cast<intptr_t>(handle));
        if (instance == nullptr || instance->faulted)
        {
            throwNativeException(env, "Script instance cannot write a global in its current state");
            return;
        }
        if (nameUtf8 == nullptr || value == nullptr)
        {
            throwNativeException(env, "A native global name and value must not be null");
            return;
        }
        const std::string name = getUtf8Bytes(env, nameUtf8);
        if (env->ExceptionCheck())
            return;
        if (name.find('\0') != std::string::npos)
        {
            throwNativeException(env, "Native global name must not contain NUL");
            return;
        }
        lua_State* state = globalState(instance, env);
        if (state == nullptr)
            return;

        ValueCodecContext context;
        if (!pushNativeValue(env, state, value, context, 0))
        {
            if (env->ExceptionCheck())
                return;
            throwNativeException(env, context.error.empty() ? "Failed to push a Luau global" : context.error);
            return;
        }
        lua_setglobal(state, name.c_str());
    }

    } // namespace leawind::luau

    /**
     * Adopts one return value of the most recent root execution as the export table.
     *
     * <p>Returns 0 on success, 1 when no root execution left values to adopt, 2 when the index is
     * out of range and 3 when the value is not a table.
     */
    jint bindExportsImpl(JNIEnv* env, jlong handle, jint index)
    {
        using namespace leawind::luau;

        auto* instance = reinterpret_cast<NativeScriptInstance*>(static_cast<intptr_t>(handle));
        if (instance == nullptr || instance->faulted || invocationSuspended(*instance))
        {
            throwNativeException(env, "Script instance cannot bind exports in its current state");
            return -1;
        }
        if (instance->lastResultRef == -1)
            return 1;
        if (index < 0 || index >= instance->lastResultCount)
            return 2;

        lua_State* thread = instance->thread;
        lua_resetthread(thread);
        lua_getref(thread, instance->lastResultRef);
        lua_rawgeti(thread, -1, index + 1);
        lua_remove(thread, -2);
        if (lua_type(thread, -1) != LUA_TTABLE)
        {
            lua_pop(thread, 1);
            return 3;
        }
        instance->adoptExports(thread, -1);
        lua_pop(thread, 1);
        return 0;
    }

    jboolean hasExportsImpl(JNIEnv*, jlong handle)
    {
        using namespace leawind::luau;

        auto* instance = reinterpret_cast<NativeScriptInstance*>(static_cast<intptr_t>(handle));
        return instance != nullptr && instance->initialized ? JNI_TRUE : JNI_FALSE;
    }


    jint gcImpl(JNIEnv* env, jlong handle, jint operation, jint data)
    {
        using namespace leawind::luau;

        auto* instance = reinterpret_cast<NativeScriptInstance*>(static_cast<intptr_t>(handle));
        if (instance == nullptr || instance->globalState == nullptr)
        {
            throwNativeException(env, "Script instance handle is invalid");
            return -1;
        }
        if (operation < static_cast<jint>(LUA_GCSTOP) || operation > static_cast<jint>(LUA_GCISPAUSED))
        {
            throwNativeException(env, "Garbage collection operation is invalid");
            return -1;
        }
        return lua_gc(instance->globalState.get(), static_cast<int>(operation), static_cast<int>(data));
    }

    jint setBreakpointImpl(JNIEnv* env, jlong handle, jbyteArray moduleNameUtf8, jint line, jboolean enabled)
    {
        using namespace leawind::luau;

        auto* instance = reinterpret_cast<NativeScriptInstance*>(static_cast<intptr_t>(handle));
        if (instance == nullptr || instance->faulted)
        {
            throwNativeException(env, "Script instance cannot change breakpoints in its current state");
            return -1;
        }
        if (line <= 0)
        {
            throwNativeException(env, "Breakpoint line must be positive");
            return -1;
        }

        const std::string moduleName = getUtf8Bytes(env, moduleNameUtf8);
        if (env->ExceptionCheck())
            return -1;
        if (moduleName.empty() || moduleName.size() > 256 || !isValidUtf8(moduleName) || moduleName.find('\0') != std::string::npos)
        {
            throwNativeException(env, "Breakpoint module name is invalid");
            return -1;
        }
        const auto module = instance->moduleBytecodes.find(moduleName);
        if (module == instance->moduleBytecodes.end())
        {
            throwNativeException(env, "Breakpoint module is not a registered source module");
            return -1;
        }

        int resolvedLine = -1;
        const auto loaded = instance->moduleClosureRefs.find(moduleName);
        if (loaded != instance->moduleClosureRefs.end())
        {
            // The registry reference and the prototype walk touch no executing stack, so the main
            // state resolves a breakpoint even while a paused coroutine holds the instance.
            lua_State* scratch = instance->globalState.get();
            lua_getref(scratch, loaded->second);
            resolvedLine = lua_breakpoint(scratch, -1, line, enabled != 0);
            lua_pop(scratch, 1);
        }
        else
        {
            lua_State* scratch = lua_newthread(instance->globalState.get());
            if (scratch == nullptr)
            {
                throwNativeException(env, "Failed to create a breakpoint resolution thread");
                return -1;
            }
            if (instance->sandboxed)
                luaL_sandboxthread(scratch);
            lua_setthreaddata(scratch, instance);
            const int loadStatus = luau_load(scratch, moduleName.c_str(), module->second.data(), module->second.size(), 0);
            if (loadStatus == LUA_OK)
                resolvedLine = lua_breakpoint(scratch, -1, line, false);
            else
                throwNativeException(env, "Failed to load source module while resolving breakpoint: " + luaError(scratch));
            lua_pop(instance->globalState.get(), 1);
            if (loadStatus != LUA_OK)
                return -1;
        }

        if (resolvedLine > 0)
        {
            if (enabled != 0)
                instance->breakpoints[moduleName].insert(resolvedLine);
            else if (auto configured = instance->breakpoints.find(moduleName); configured != instance->breakpoints.end())
            {
                configured->second.erase(resolvedLine);
                if (configured->second.empty())
                    instance->breakpoints.erase(configured);
            }
        }
        return static_cast<jint>(resolvedLine);
    }

    struct CoverageEntry
    {
        std::string name;
        int linedefined = 0;
        int depth = 0;
        std::vector<jint> lineHits;
    };

    struct CoverageWalk
    {
        std::vector<CoverageEntry> functions;
        bool stopped = false;
    };

    /**
     * Copies one function lua_getcoverage reports. The walk cannot report a failure back into the
     * VM, so an allocation failure stops the collection and leaves the failure to the caller; no
     * exception leaves this frame and no JNI call is made here.
     */
    void collectCoverage(void* context, const char* function, int linedefined, int depth, const int* hits, size_t size)
    {
        auto* walk = static_cast<CoverageWalk*>(context);
        if (walk->stopped)
            return;

        try
        {
            CoverageEntry entry;
            entry.name = function == nullptr ? std::string() : std::string(function);
            entry.linedefined = linedefined;
            entry.depth = depth;
            // Upstream indexes the hit counts by absolute line number and marks a line that carries
            // no coverage instruction with -1, so the array travels as the VM reported it.
            entry.lineHits.assign(hits, hits + size);
            walk->functions.push_back(std::move(entry));
        }
        catch (...)
        {
            walk->stopped = true;
        }
    }

    jobjectArray newCoverageArray(JNIEnv* env, const CoverageWalk& walk)
    {
        using namespace leawind::luau;

        const JniSymbols* symbols = jniSymbols(env);
        if (symbols == nullptr)
            return nullptr;

        jobjectArray result = env->NewObjectArray(static_cast<jsize>(walk.functions.size()), symbols->functionCoverage, nullptr);
        if (result == nullptr)
            return nullptr;

        for (size_t index = 0; index < walk.functions.size(); ++index)
        {
            const CoverageEntry& entry = walk.functions[index];
            jbyteArray name = newByteArray(env, entry.name);
            jintArray lineHits = env->NewIntArray(static_cast<jsize>(entry.lineHits.size()));
            if (name == nullptr || lineHits == nullptr)
            {
                if (name != nullptr)
                    env->DeleteLocalRef(name);
                if (lineHits != nullptr)
                    env->DeleteLocalRef(lineHits);
                env->DeleteLocalRef(result);
                return nullptr;
            }
            if (!entry.lineHits.empty())
            {
                env->SetIntArrayRegion(lineHits, 0, static_cast<jsize>(entry.lineHits.size()), entry.lineHits.data());
            }
            jobject coverage = env->NewObject(
                symbols->functionCoverage,
                symbols->functionCoverageConstructor,
                name,
                static_cast<jint>(entry.linedefined),
                static_cast<jint>(entry.depth),
                lineHits
            );
            env->DeleteLocalRef(name);
            env->DeleteLocalRef(lineHits);
            if (coverage == nullptr)
            {
                env->DeleteLocalRef(result);
                return nullptr;
            }
            env->SetObjectArrayElement(result, static_cast<jsize>(index), coverage);
            env->DeleteLocalRef(coverage);
            if (env->ExceptionCheck())
            {
                env->DeleteLocalRef(result);
                return nullptr;
            }
        }
        return result;
    }

    jobjectArray collectCoverageOfTop(JNIEnv* env, lua_State* thread, int top);

    jobjectArray coverageImpl(JNIEnv* env, jlong handle, jbyteArray moduleNameUtf8)
    {
        using namespace leawind::luau;

        auto* instance = reinterpret_cast<NativeScriptInstance*>(static_cast<intptr_t>(handle));
        if (instance == nullptr || instance->faulted || instance->thread == nullptr)
        {
            throwNativeException(env, "Script instance cannot report coverage in its current state");
            return nullptr;
        }

        const std::string moduleName = getUtf8Bytes(env, moduleNameUtf8);
        if (env->ExceptionCheck())
            return nullptr;

        const JniSymbols* symbols = jniSymbols(env);
        if (symbols == nullptr)
            return nullptr;
        const auto loaded = instance->moduleClosureRefs.find(moduleName);
        if (loaded == instance->moduleClosureRefs.end())
            return env->NewObjectArray(0, symbols->functionCoverage, nullptr);

        lua_State* thread = instance->thread;
        const int top = lua_gettop(thread);
        lua_getref(thread, loaded->second);
        if (!lua_isfunction(thread, -1))
        {
            lua_settop(thread, top);
            throwNativeException(env, "Retained module root is not a Luau function");
            return nullptr;
        }
        jobjectArray result = collectCoverageOfTop(env, thread, top);
        lua_settop(thread, top);
        return result;
    }

    /**
     * Walks the coverage of the function at the top of the stack with lua_getcoverage, which is the
     * upstream call: it takes the function index the host holds a value for and reports every proto
     * reachable from it.
     */
    jobjectArray collectCoverageOfTop(JNIEnv* env, lua_State* thread, int top)
    {
        using namespace leawind::luau;

        CoverageWalk walk;
        try
        {
            lua_getcoverage(thread, -1, &walk, collectCoverage);
        }
        catch (const std::exception& exception)
        {
            lua_settop(thread, top);
            throwNativeException(env, std::string("Native Luau failure: ") + exception.what());
            return nullptr;
        }
        catch (...)
        {
            lua_settop(thread, top);
            throwNativeException(env, "Unknown native Luau failure");
            return nullptr;
        }
        if (walk.stopped)
        {
            lua_settop(thread, top);
            throwNativeException(env, "Failed to collect Luau coverage");
            return nullptr;
        }
        return newCoverageArray(env, walk);
    }

    /** Walks the coverage of one closure handle the host holds. */
    jobjectArray coverageReferenceImpl(JNIEnv* env, jlong handle, jlong referenceId)
    {
        using namespace leawind::luau;

        auto* instance = reinterpret_cast<NativeScriptInstance*>(static_cast<intptr_t>(handle));
        if (instance == nullptr || instance->faulted || instance->thread == nullptr)
        {
            throwNativeException(env, "Script instance cannot report coverage in its current state");
            return nullptr;
        }
        lua_State* thread = instance->thread;
        const int top = lua_gettop(thread);
        if (!instance->pushReference(thread, referenceId))
        {
            throwNativeException(env, "A Luau handle does not belong to this script instance");
            return nullptr;
        }
        if (!lua_isfunction(thread, -1))
        {
            lua_settop(thread, top);
            throwNativeException(env, "A coverage handle must name a Luau function");
            return nullptr;
        }
        jobjectArray result = collectCoverageOfTop(env, thread, top);
        lua_settop(thread, top);
        return result;
    }

    jint debugAtBreakpointImpl(JNIEnv* env, jlong handle, jlong threadId)
    {
        using namespace leawind::luau;

        auto* instance = requireDebugInstance(env, handle, true);
        if (instance == nullptr)
            return 0;
        lua_State* thread = requireDebugThread(env, *instance, threadId);
        if (thread == nullptr)
            return 0;
        return lua_atbreakpoint(thread);
    }

    void requestPauseInstanceImpl(JNIEnv* env, jlong handle)
    {
        using namespace leawind::luau;

        auto* instance = reinterpret_cast<NativeScriptInstance*>(static_cast<intptr_t>(handle));
        if (instance == nullptr)
        {
            throwNativeException(env, "Script instance handle is null");
            return;
        }
        instance->context.pauseRequested.store(true);
    }

    void requestTerminateInstanceImpl(JNIEnv* env, jlong handle)
    {
        using namespace leawind::luau;

        auto* instance = reinterpret_cast<NativeScriptInstance*>(static_cast<intptr_t>(handle));
        if (instance == nullptr)
        {
            throwNativeException(env, "Script instance handle is null");
            return;
        }
        instance->context.terminateRequested.store(true);
    }

    jobject resumeInstanceImpl(JNIEnv* env, jlong handle, jobject hostContext, jint requestedStepMode)
    {
        using namespace leawind::luau;

        auto* instance = reinterpret_cast<NativeScriptInstance*>(static_cast<intptr_t>(handle));
        if (instance == nullptr || instance->faulted || !instance->paused || instance->activeOperation == ActiveOperation::None ||
            instance->pausedThreads.empty() || instance->pausedThreads.back() != instance->thread)
        {
            throwNativeException(env, "Script instance is not in a resumable debugger pause");
            return nullptr;
        }
        if (hostContext == nullptr)
        {
            throwNativeException(env, "Native host call context must not be null");
            return nullptr;
        }
        if (requestedStepMode < 0 || requestedStepMode > 3)
        {
            throwNativeException(env, "Native debugger step mode is invalid");
            return nullptr;
        }
        if (instance->context.terminateRequested.exchange(false))
            return terminatePausedExecution(env, *instance, "Luau execution was terminated by a pending debugger request");
        instance->context.pauseRequested.store(false);

        const ActiveOperation operation = instance->activeOperation;
        const bool resumeFromBreakpoint = instance->pauseSnapshot.has_value() && instance->pauseSnapshot->reason == 0;
        if (requestedStepMode == 0)
            clearSingleStep(*instance);
        else
        {
            instance->stepMode = static_cast<StepMode>(requestedStepMode);
            instance->stepStartModule = instance->pauseSnapshot->moduleName;
            instance->stepStartLine = instance->pauseSnapshot->line;
            instance->stepStartDepth = instance->pauseSnapshot->stackDepth;
        }
        instance->releaseDebugFunctions();
        instance->paused = false;
        instance->pauseSnapshot.reset();
        instance->skipBreakpointOnce = resumeFromBreakpoint;
        instance->currentHostContext = hostContext;
        startExecutionSegment(instance->thread, instance->context);
        const int executionStatus = resumePausedThreadChain(*instance, false);
        finishExecutionSegment(instance->thread, instance->context);
        instance->currentHostContext = nullptr;

        jobject result = finishExecution(
            env, *instance, executionStatus, operation == ActiveOperation::Initialize ? 1 : -1, operation != ActiveOperation::InvokeExport
        );
        if (!executionSuspended(instance->context.lastStatus))
        {
            instance->skipBreakpointOnce = false;
            instance->loadingModules.erase(instance->rootModuleName);
            instance->activeOperation = ActiveOperation::None;
        }
        if (result == nullptr)
            instance->faulted = true;
        return result;
    }

    /**
     * Continues a debugger pause by raising an error value in the coroutine that stopped.
     *
     * This is the upstream {@code lua_resumeerror}: the value goes through the program's own
     * protected calls, so a pcall standing above the pause handles the stop as an ordinary error
     * instead of the invocation being discarded.
     */
    jobject resumeInstanceErrorImpl(JNIEnv* env, jlong handle, jobject hostContext, jobject errorValue)
    {
        using namespace leawind::luau;

        auto* instance = reinterpret_cast<NativeScriptInstance*>(static_cast<intptr_t>(handle));
        if (instance == nullptr || instance->faulted || !instance->paused || instance->activeOperation == ActiveOperation::None ||
            instance->pausedThreads.empty() || instance->pausedThreads.back() != instance->thread)
        {
            throwNativeException(env, "Script instance is not in a resumable debugger pause");
            return nullptr;
        }
        if (hostContext == nullptr)
        {
            throwNativeException(env, "Native host call context must not be null");
            return nullptr;
        }
        if (errorValue == nullptr)
        {
            throwNativeException(env, "Native resume error value must not be null");
            return nullptr;
        }

        lua_State* innermost = instance->pausedThreads.front();
        if (innermost == nullptr)
        {
            throwNativeException(env, "Debugger pause carries no suspended coroutine");
            return nullptr;
        }

        const int innermostTop = lua_gettop(innermost);
        ValueCodecContext valueContext;
        if (!pushDebugWriteValue(env, innermost, *instance, errorValue, valueContext))
        {
            lua_settop(innermost, innermostTop);
            if (!env->ExceptionCheck())
                throwNativeException(env, valueContext.error.empty() ? "Failed to decode the resume error value" : valueContext.error);
            return nullptr;
        }

        const ActiveOperation operation = instance->activeOperation;
        if (instance->context.terminateRequested.exchange(false))
            return terminatePausedExecution(env, *instance, "Luau execution was terminated by a pending debugger request");
        instance->context.pauseRequested.store(false);
        instance->releaseDebugFunctions();
        instance->paused = false;
        instance->pauseSnapshot.reset();
        instance->skipBreakpointOnce = false;
        clearSingleStep(*instance);
        instance->currentHostContext = hostContext;
        startExecutionSegment(instance->thread, instance->context);
        const int executionStatus = resumePausedThreadChain(*instance, true);
        finishExecutionSegment(instance->thread, instance->context);
        instance->currentHostContext = nullptr;

        jobject result = finishExecution(
            env, *instance, executionStatus, operation == ActiveOperation::Initialize ? 1 : -1, operation != ActiveOperation::InvokeExport
        );
        if (!executionSuspended(instance->context.lastStatus))
        {
            instance->loadingModules.erase(instance->rootModuleName);
            instance->activeOperation = ActiveOperation::None;
        }
        if (result == nullptr)
            instance->faulted = true;
        return result;
    }

    jobject resumeYieldedInstanceImpl(JNIEnv* env, jlong handle, jobjectArray values, jobject hostContext)
    {
        using namespace leawind::luau;

        auto* instance = reinterpret_cast<NativeScriptInstance*>(static_cast<intptr_t>(handle));
        if (instance == nullptr || instance->faulted || !yieldSuspended(*instance))
        {
            throwNativeException(env, "Script instance is not suspended by a yield");
            return nullptr;
        }
        if (hostContext == nullptr)
        {
            throwNativeException(env, "Native host call context must not be null");
            return nullptr;
        }
        if (values == nullptr)
        {
            throwNativeException(env, "Native yielded resume values must not be null");
            return nullptr;
        }

        lua_State* thread = instance->thread;
        // Drop the yielded values; the resume arguments take their place at the top of the stack.
        lua_settop(thread, 0);
        ValueCodecContext valueContext;
        const jsize valueCount = env->GetArrayLength(values);
        for (jsize index = 0; index < valueCount; ++index)
        {
            jobject value = env->GetObjectArrayElement(values, index);
            if (value == nullptr || !pushNativeValue(env, thread, value, valueContext, 0))
            {
                if (value != nullptr)
                    env->DeleteLocalRef(value);
                if (!env->ExceptionCheck())
                    throwNativeException(env, valueContext.error.empty() ? "Failed to decode yielded resume values" : valueContext.error);
                return nullptr;
            }
            env->DeleteLocalRef(value);
        }

        const ActiveOperation operation = instance->activeOperation;
        instance->currentHostContext = hostContext;
        startExecutionSegment(thread, instance->context);
        const int executionStatus = lua_resume(thread, nullptr, valueCount);
        finishExecutionSegment(thread, instance->context);
        instance->currentHostContext = nullptr;

        jobject result = finishExecution(
            env, *instance, executionStatus, operation == ActiveOperation::Initialize ? 1 : -1, operation != ActiveOperation::InvokeExport
        );
        if (!executionSuspended(instance->context.lastStatus))
        {
            instance->loadingModules.erase(instance->rootModuleName);
            instance->activeOperation = ActiveOperation::None;
        }
        if (result == nullptr)
            instance->faulted = true;
        return result;
    }

    jobject resumeYieldedErrorInstanceImpl(JNIEnv* env, jlong handle, jobject errorValue, jobject hostContext)
    {
        using namespace leawind::luau;

        auto* instance = reinterpret_cast<NativeScriptInstance*>(static_cast<intptr_t>(handle));
        if (instance == nullptr || instance->faulted || !yieldSuspended(*instance))
        {
            throwNativeException(env, "Script instance is not suspended by a yield");
            return nullptr;
        }
        if (hostContext == nullptr)
        {
            throwNativeException(env, "Native host call context must not be null");
            return nullptr;
        }
        if (errorValue == nullptr)
        {
            throwNativeException(env, "Native resume error value must not be null");
            return nullptr;
        }

        lua_State* thread = instance->thread;
        // Drop the yielded values; lua_resumeerror raises the value left at the top of the stack.
        lua_settop(thread, 0);
        ValueCodecContext valueContext;
        if (!pushNativeValue(env, thread, errorValue, valueContext, 0))
        {
            if (!env->ExceptionCheck())
                throwNativeException(env, valueContext.error.empty() ? "Failed to decode the resume error value" : valueContext.error);
            return nullptr;
        }

        const ActiveOperation operation = instance->activeOperation;
        instance->currentHostContext = hostContext;
        startExecutionSegment(thread, instance->context);
        const int executionStatus = lua_resumeerror(thread, nullptr);
        finishExecutionSegment(thread, instance->context);
        instance->currentHostContext = nullptr;

        jobject result = finishExecution(
            env, *instance, executionStatus, operation == ActiveOperation::Initialize ? 1 : -1, operation != ActiveOperation::InvokeExport
        );
        if (!executionSuspended(instance->context.lastStatus))
        {
            instance->loadingModules.erase(instance->rootModuleName);
            instance->activeOperation = ActiveOperation::None;
        }
        if (result == nullptr)
            instance->faulted = true;
        return result;
    }

    jobject terminatePausedInstanceImpl(JNIEnv* env, jlong handle)
    {
        using namespace leawind::luau;

        auto* instance = reinterpret_cast<NativeScriptInstance*>(static_cast<intptr_t>(handle));
        if (instance == nullptr || instance->faulted || !instance->paused || instance->activeOperation == ActiveOperation::None)
        {
            throwNativeException(env, "Script instance is not in a terminable debugger pause");
            return nullptr;
        }

        return terminatePausedExecution(env, *instance, "Luau execution was terminated while paused");
    }

    JNIEXPORT jobject JNICALL Java_io_github_leawind_luau_internal_jni_NativeBindings_compileWithOptions(
        JNIEnv* env,
        jclass bindingClass,
        jbyteArray chunkNameUtf8,
        jbyteArray sourceUtf8,
        jint optimizationLevel,
        jint debugLevel,
        jint typeInfoLevel,
        jint coverageLevel,
        jbyteArray vectorLibUtf8,
        jbyteArray vectorCtorUtf8,
        jbyteArray vectorTypeUtf8,
        jint vectorPrecision,
        jobjectArray mutableGlobalsUtf8,
        jobjectArray userdataTypesUtf8,
        jobjectArray librariesWithKnownMembersUtf8,
        jobject libraryMemberTypeCallbackObject,
        jobject libraryMemberConstantCallbackObject,
        jobjectArray disabledBuiltinsUtf8
    )
    {
        using namespace leawind::luau;
        return guardNativeCall<jobject>(
            env,
            [&]()
            {
                return compileImpl(
                    env,
                    bindingClass,
                    chunkNameUtf8,
                    sourceUtf8,
                    optimizationLevel,
                    debugLevel,
                    typeInfoLevel,
                    coverageLevel,
                    vectorLibUtf8,
                    vectorCtorUtf8,
                    vectorTypeUtf8,
                    vectorPrecision,
                    mutableGlobalsUtf8,
                    userdataTypesUtf8,
                    librariesWithKnownMembersUtf8,
                    libraryMemberTypeCallbackObject,
                    libraryMemberConstantCallbackObject,
                    disabledBuiltinsUtf8
                );
            }
        );
    }

    JNIEXPORT jobjectArray JNICALL Java_io_github_leawind_luau_internal_jni_NativeBindings_typecheckModules(
        JNIEnv* env,
        jclass bindingClass,
        jbyteArray rootModuleNameUtf8,
        jobjectArray moduleNamesUtf8,
        jobjectArray sourcesUtf8,
        jobjectArray hostModuleNamesUtf8,
        jobjectArray hostModuleDeclarationsUtf8,
        jobjectArray globalNamesUtf8,
        jobjectArray globalTypeExprsUtf8,
        jint mode,
        jint solverMode,
        jboolean runLintChecks,
        jdouble moduleTimeLimitSeconds,
        jboolean applyInternalLimitScaling,
        jint libraryMask
    )
    {
        using namespace leawind::luau;
        return guardNativeCall<jobjectArray>(
            env,
            [&]()
            {
                return typecheckImpl(
                    env,
                    bindingClass,
                    rootModuleNameUtf8,
                    moduleNamesUtf8,
                    sourcesUtf8,
                    hostModuleNamesUtf8,
                    hostModuleDeclarationsUtf8,
                    globalNamesUtf8,
                    globalTypeExprsUtf8,
                    mode,
                    solverMode,
                    runLintChecks,
                    moduleTimeLimitSeconds,
                    applyInternalLimitScaling,
                    libraryMask
                );
            }
        );
    }

    JNIEXPORT jobject JNICALL Java_io_github_leawind_luau_internal_jni_NativeBindings_execute(
        JNIEnv* env,
        jclass bindingClass,
        jbyteArray rootModuleNameUtf8,
        jobjectArray moduleNamesUtf8,
        jobjectArray bytecodeArrays,
        jobject hostRegistry,
        jobject hostContext,
        jlong maxRuntimeNanos,
        jlong maxInterruptChecks,
        jlong maxHostCalls,
        jlong maxHostOutputBytes,
        jlong maxMemoryBytes
    )
    {
        using namespace leawind::luau;
        return guardNativeCall<jobject>(
            env,
            [&]()
            {
                return executeImpl(
                    env,
                    bindingClass,
                    rootModuleNameUtf8,
                    moduleNamesUtf8,
                    bytecodeArrays,
                    hostRegistry,
                    hostContext,
                    maxRuntimeNanos,
                    maxInterruptChecks,
                    maxHostCalls,
                    maxHostOutputBytes,
                    maxMemoryBytes,
                    ALL_BUILTIN_LIBRARIES
                );
            }
        );
    }

    JNIEXPORT jlong JNICALL Java_io_github_leawind_luau_internal_jni_NativeBindings_createInstance(
        JNIEnv* env,
        jclass,
        jbyteArray rootModuleNameUtf8,
        jobjectArray moduleNamesUtf8,
        jobjectArray bytecodeArrays,
        jobject hostRegistry,
        jobjectArray globalNamesUtf8,
        jobjectArray globalValues,
        jlong maxMemoryBytes,
        jobject hostCallbacks,
        jint libraryMask,
        jboolean sandboxed,
        jboolean hostTablesReadonly,
        jboolean requireGlobal,
        jobject requireLoader,
        jobjectArray extensionLibraryNamesUtf8,
        jobjectArray extensionKeysUtf8,
        jobjectArray extensionValues
    )
    {
        using namespace leawind::luau;
        try
        {
            return createInstanceImpl(
                env,
                rootModuleNameUtf8,
                moduleNamesUtf8,
                bytecodeArrays,
                hostRegistry,
                globalNamesUtf8,
                globalValues,
                maxMemoryBytes,
                hostCallbacks,
                libraryMask,
                sandboxed,
                hostTablesReadonly,
                requireGlobal,
                requireLoader,
                extensionLibraryNamesUtf8,
                extensionKeysUtf8,
                extensionValues
            );
        }
        catch (const std::exception& exception)
        {
            if (!env->ExceptionCheck())
                throwNativeException(env, std::string("Native Luau failure: ") + exception.what());
        }
        catch (...)
        {
            if (!env->ExceptionCheck())
                throwNativeException(env, "Unknown native Luau failure");
        }
        return 0;
    }


    JNIEXPORT jobject JNICALL Java_io_github_leawind_luau_internal_jni_NativeBindings_executeInstance(
        JNIEnv* env,
        jclass,
        jlong handle,
        jobject hostContext,
        jlong maxRuntimeNanos,
        jlong maxInterruptChecks,
        jlong maxHostCalls,
        jlong maxHostOutputBytes
    )
    {
        using namespace leawind::luau;
        return guardNativeCall<jobject>(
            env,
            [&]()
            {
                return executeInstanceImpl(env, handle, hostContext, maxRuntimeNanos, maxInterruptChecks, maxHostCalls, maxHostOutputBytes);
            }
        );
    }

    JNIEXPORT jobject JNICALL Java_io_github_leawind_luau_internal_jni_NativeBindings_initializeInstance(
        JNIEnv* env,
        jclass,
        jlong handle,
        jobject hostContext,
        jlong maxRuntimeNanos,
        jlong maxInterruptChecks,
        jlong maxHostCalls,
        jlong maxHostOutputBytes
    )
    {
        using namespace leawind::luau;
        return guardNativeCall<jobject>(
            env,
            [&]()
            {
                return initializeInstanceImpl(env, handle, hostContext, maxRuntimeNanos, maxInterruptChecks, maxHostCalls, maxHostOutputBytes);
            }
        );
    }

    JNIEXPORT jobject JNICALL Java_io_github_leawind_luau_internal_jni_NativeBindings_call(
        JNIEnv* env,
        jclass,
        jlong handle,
        jobject callable,
        jobjectArray arguments,
        jobject hostContext,
        jlong maxRuntimeNanos,
        jlong maxInterruptChecks,
        jlong maxHostCalls,
        jlong maxHostOutputBytes
    )
    {
        using namespace leawind::luau;
        return guardNativeCall<jobject>(
            env,
            [&]()
            {
                return callImpl(env, handle, callable, arguments, hostContext, maxRuntimeNanos, maxInterruptChecks, maxHostCalls, maxHostOutputBytes);
            }
        );
    }

    JNIEXPORT jobject JNICALL Java_io_github_leawind_luau_internal_jni_NativeBindings_callExport(
        JNIEnv* env,
        jclass,
        jlong handle,
        jbyteArray exportNameUtf8,
        jobjectArray arguments,
        jobject hostContext,
        jlong maxRuntimeNanos,
        jlong maxInterruptChecks,
        jlong maxHostCalls,
        jlong maxHostOutputBytes
    )
    {
        using namespace leawind::luau;
        return guardNativeCall<jobject>(
            env,
            [&]()
            {
                return callExportImpl(
                    env, handle, exportNameUtf8, arguments, hostContext, maxRuntimeNanos, maxInterruptChecks, maxHostCalls, maxHostOutputBytes
                );
            }
        );
    }

    JNIEXPORT jint JNICALL Java_io_github_leawind_luau_internal_jni_NativeBindings_bindExports(JNIEnv* env, jclass, jlong handle, jint index)
    {
        using namespace leawind::luau;
        try
        {
            return bindExportsImpl(env, handle, index);
        }
        catch (const std::exception& exception)
        {
            if (!env->ExceptionCheck())
                throwNativeException(env, std::string("Native Luau failure: ") + exception.what());
        }
        catch (...)
        {
            if (!env->ExceptionCheck())
                throwNativeException(env, "Unknown native Luau failure");
        }
        return -1;
    }

    JNIEXPORT jboolean JNICALL Java_io_github_leawind_luau_internal_jni_NativeBindings_hasExports(JNIEnv* env, jclass, jlong handle)
    {
        using namespace leawind::luau;
        try
        {
            return hasExportsImpl(env, handle);
        }
        catch (const std::exception& exception)
        {
            if (!env->ExceptionCheck())
                throwNativeException(env, std::string("Native Luau failure: ") + exception.what());
        }
        catch (...)
        {
            if (!env->ExceptionCheck())
                throwNativeException(env, "Unknown native Luau failure");
        }
        return JNI_FALSE;
    }

    JNIEXPORT jobject JNICALL Java_io_github_leawind_luau_internal_jni_NativeBindings_invokeReference(
        JNIEnv* env,
        jclass,
        jlong handle,
        jlong referenceId,
        jobjectArray arguments
    )
    {
        using namespace leawind::luau;
        return guardNativeCall<jobject>(
            env,
            [&]()
            {
                return invokeReferenceImpl(env, handle, referenceId, arguments);
            }
        );
    }

    JNIEXPORT void JNICALL Java_io_github_leawind_luau_internal_jni_NativeBindings_releaseReference(JNIEnv*, jclass, jlong handle, jlong referenceId)
    {
        using namespace leawind::luau;
        releaseReferenceImpl(handle, referenceId);
    }

    JNIEXPORT jobject JNICALL
    Java_io_github_leawind_luau_internal_jni_NativeBindings_referenceGet(JNIEnv* env, jclass, jlong handle, jlong referenceId, jobject key)
    {
        using namespace leawind::luau;
        return guardNativeCall<jobject>(
            env,
            [&]()
            {
                return referenceGetImpl(env, handle, referenceId, key);
            }
        );
    }

    JNIEXPORT void JNICALL Java_io_github_leawind_luau_internal_jni_NativeBindings_referenceSet(
        JNIEnv* env,
        jclass,
        jlong handle,
        jlong referenceId,
        jobject key,
        jobject value
    )
    {
        using namespace leawind::luau;
        try
        {
            referenceSetImpl(env, handle, referenceId, key, value);
        }
        catch (const std::exception& exception)
        {
            if (!env->ExceptionCheck())
                throwNativeException(env, std::string("Native Luau failure: ") + exception.what());
        }
        catch (...)
        {
            if (!env->ExceptionCheck())
                throwNativeException(env, "Unknown native Luau failure");
        }
    }

    JNIEXPORT jint JNICALL
    Java_io_github_leawind_luau_internal_jni_NativeBindings_referenceLength(JNIEnv* env, jclass, jlong handle, jlong referenceId)
    {
        using namespace leawind::luau;
        try
        {
            return referenceLengthImpl(env, handle, referenceId);
        }
        catch (const std::exception& exception)
        {
            if (!env->ExceptionCheck())
                throwNativeException(env, std::string("Native Luau failure: ") + exception.what());
        }
        catch (...)
        {
            if (!env->ExceptionCheck())
                throwNativeException(env, "Unknown native Luau failure");
        }
        return -1;
    }

    JNIEXPORT jobject JNICALL
    Java_io_github_leawind_luau_internal_jni_NativeBindings_referenceEntries(JNIEnv* env, jclass, jlong handle, jlong referenceId)
    {
        using namespace leawind::luau;
        return guardNativeCall<jobject>(
            env,
            [&]()
            {
                return referenceEntriesImpl(env, handle, referenceId);
            }
        );
    }

    JNIEXPORT jobject JNICALL
    Java_io_github_leawind_luau_internal_jni_NativeBindings_getGlobal(JNIEnv* env, jclass, jlong handle, jbyteArray nameUtf8)
    {
        using namespace leawind::luau;
        return guardNativeCall<jobject>(
            env,
            [&]()
            {
                return getGlobalImpl(env, handle, nameUtf8);
            }
        );
    }

    JNIEXPORT void JNICALL
    Java_io_github_leawind_luau_internal_jni_NativeBindings_setGlobal(JNIEnv* env, jclass, jlong handle, jbyteArray nameUtf8, jobject value)
    {
        using namespace leawind::luau;
        try
        {
            setGlobalImpl(env, handle, nameUtf8, value);
        }
        catch (const std::exception& exception)
        {
            if (!env->ExceptionCheck())
                throwNativeException(env, std::string("Native Luau failure: ") + exception.what());
        }
        catch (...)
        {
            if (!env->ExceptionCheck())
                throwNativeException(env, "Unknown native Luau failure");
        }
    }


    JNIEXPORT jint JNICALL Java_io_github_leawind_luau_internal_jni_NativeBindings_setBreakpoint(
        JNIEnv* env,
        jclass,
        jlong handle,
        jbyteArray moduleNameUtf8,
        jint line,
        jboolean enabled
    )
    {
        using namespace leawind::luau;
        try
        {
            return setBreakpointImpl(env, handle, moduleNameUtf8, line, enabled);
        }
        catch (const std::exception& exception)
        {
            if (!env->ExceptionCheck())
                throwNativeException(env, std::string("Native Luau failure: ") + exception.what());
        }
        catch (...)
        {
            if (!env->ExceptionCheck())
                throwNativeException(env, "Unknown native Luau failure");
        }
        return -1;
    }

    JNIEXPORT void JNICALL Java_io_github_leawind_luau_internal_jni_NativeBindings_requestPauseInstance(JNIEnv* env, jclass, jlong handle)
    {
        requestPauseInstanceImpl(env, handle);
    }

    JNIEXPORT void JNICALL Java_io_github_leawind_luau_internal_jni_NativeBindings_requestTerminateInstance(JNIEnv* env, jclass, jlong handle)
    {
        requestTerminateInstanceImpl(env, handle);
    }

    JNIEXPORT jobject JNICALL
    Java_io_github_leawind_luau_internal_jni_NativeBindings_resumeInstance(JNIEnv* env, jclass, jlong handle, jobject hostContext, jint stepMode)
    {
        using namespace leawind::luau;
        return guardNativeCall<jobject>(
            env,
            [&]()
            {
                return resumeInstanceImpl(env, handle, hostContext, stepMode);
            }
        );
    }

    JNIEXPORT jobject JNICALL Java_io_github_leawind_luau_internal_jni_NativeBindings_resumeInstanceError(
        JNIEnv* env,
        jclass,
        jlong handle,
        jobject hostContext,
        jobject errorValue
    )
    {
        using namespace leawind::luau;
        return guardNativeCall<jobject>(
            env,
            [&]()
            {
                return resumeInstanceErrorImpl(env, handle, hostContext, errorValue);
            }
        );
    }

    JNIEXPORT jobject JNICALL Java_io_github_leawind_luau_internal_jni_NativeBindings_resumeYieldedInstance(
        JNIEnv* env,
        jclass,
        jlong handle,
        jobjectArray values,
        jobject hostContext
    )
    {
        using namespace leawind::luau;
        return guardNativeCall<jobject>(
            env,
            [&]()
            {
                return resumeYieldedInstanceImpl(env, handle, values, hostContext);
            }
        );
    }

    JNIEXPORT jobject JNICALL Java_io_github_leawind_luau_internal_jni_NativeBindings_resumeYieldedErrorInstance(
        JNIEnv* env,
        jclass,
        jlong handle,
        jobject errorValue,
        jobject hostContext
    )
    {
        using namespace leawind::luau;
        return guardNativeCall<jobject>(
            env,
            [&]()
            {
                return resumeYieldedErrorInstanceImpl(env, handle, errorValue, hostContext);
            }
        );
    }

    JNIEXPORT jobject JNICALL Java_io_github_leawind_luau_internal_jni_NativeBindings_terminatePausedInstance(JNIEnv* env, jclass, jlong handle)
    {
        using namespace leawind::luau;
        return guardNativeCall<jobject>(
            env,
            [&]()
            {
                return terminatePausedInstanceImpl(env, handle);
            }
        );
    }

    JNIEXPORT void JNICALL Java_io_github_leawind_luau_internal_jni_NativeBindings_closeInstance(JNIEnv*, jclass, jlong handle)
    {
        using namespace leawind::luau;
        delete reinterpret_cast<NativeScriptInstance*>(static_cast<intptr_t>(handle));
    }


    JNIEXPORT jint JNICALL Java_io_github_leawind_luau_internal_jni_NativeBindings_gc(JNIEnv* env, jclass, jlong handle, jint operation, jint data)
    {
        using namespace leawind::luau;
        try
        {
            return gcImpl(env, handle, operation, data);
        }
        catch (const std::exception& exception)
        {
            if (!env->ExceptionCheck())
                throwNativeException(env, std::string("Native Luau failure: ") + exception.what());
        }
        catch (...)
        {
            if (!env->ExceptionCheck())
                throwNativeException(env, "Unknown native Luau failure");
        }
        return -1;
    }

    /**
     * Resolves the lua_CompileConstant pointer of one callback invocation. The setters are only
     * reachable from inside a callback, so the thread local context is the only owner of the strings
     * a callback stores and it outlives luau_compile.
     */
    lua_CompileConstant* compileConstantPointer(JNIEnv* env, jlong constantHandle)
    {
        using namespace leawind::luau;

        if (activeCompileCallbacks == nullptr)
        {
            throwIllegalStateException(env, "A compile constant can only be set while a compile option callback runs");
            return nullptr;
        }
        if (constantHandle == 0)
        {
            throwIllegalStateException(env, "Compile constant handle is null");
            return nullptr;
        }
        // Upstream passes a pointer to storage owned by the compiler call, so a handle that was
        // saved from an earlier callback points at a stack slot the compiler has left.
        auto* constant = reinterpret_cast<lua_CompileConstant*>(static_cast<intptr_t>(constantHandle));
        if (constant != activeCompileCallbacks->activeConstant)
        {
            throwIllegalStateException(env, "A compile constant is only valid while the callback it was passed to runs");
            return nullptr;
        }
        return constant;
    }

    JNIEXPORT void JNICALL Java_io_github_leawind_luau_internal_jni_NativeBindings_setCompileConstantNil(JNIEnv* env, jclass, jlong constantHandle)
    {
        lua_CompileConstant* constant = compileConstantPointer(env, constantHandle);
        if (constant != nullptr)
            luau_set_compile_constant_nil(constant);
    }

    JNIEXPORT void JNICALL
    Java_io_github_leawind_luau_internal_jni_NativeBindings_setCompileConstantBoolean(JNIEnv* env, jclass, jlong constantHandle, jboolean value)
    {
        lua_CompileConstant* constant = compileConstantPointer(env, constantHandle);
        if (constant != nullptr)
            luau_set_compile_constant_boolean(constant, value != 0 ? 1 : 0);
    }

    JNIEXPORT void JNICALL
    Java_io_github_leawind_luau_internal_jni_NativeBindings_setCompileConstantNumber(JNIEnv* env, jclass, jlong constantHandle, jdouble value)
    {
        lua_CompileConstant* constant = compileConstantPointer(env, constantHandle);
        if (constant != nullptr)
            luau_set_compile_constant_number(constant, value);
    }

    JNIEXPORT void JNICALL Java_io_github_leawind_luau_internal_jni_NativeBindings_setCompileConstantVector(
        JNIEnv* env,
        jclass,
        jlong constantHandle,
        jfloat x,
        jfloat y,
        jfloat z,
        jfloat w
    )
    {
        lua_CompileConstant* constant = compileConstantPointer(env, constantHandle);
        if (constant != nullptr)
            luau_set_compile_constant_vector(constant, x, y, z, w);
    }

    JNIEXPORT void JNICALL Java_io_github_leawind_luau_internal_jni_NativeBindings_setCompileConstantVectord(
        JNIEnv* env,
        jclass,
        jlong constantHandle,
        jdouble x,
        jdouble y,
        jdouble z,
        jdouble w
    )
    {
        lua_CompileConstant* constant = compileConstantPointer(env, constantHandle);
        if (constant != nullptr)
            luau_set_compile_constant_vectord(constant, x, y, z, w);
    }

    JNIEXPORT void JNICALL
    Java_io_github_leawind_luau_internal_jni_NativeBindings_setCompileConstantString(JNIEnv* env, jclass, jlong constantHandle, jbyteArray valueBytes)
    {
        using namespace leawind::luau;

        lua_CompileConstant* constant = compileConstantPointer(env, constantHandle);
        if (constant == nullptr)
            return;

        // The setter takes a length, so the value is passed through unchanged: it may carry any
        // byte, including NUL and sequences that are not UTF-8.
        std::string value = getUtf8Bytes(env, valueBytes);
        if (env->ExceptionCheck())
            return;
        activeCompileCallbacks->ownedStrings.push_back(std::move(value));
        const std::string& owned = activeCompileCallbacks->ownedStrings.back();
        luau_set_compile_constant_string(constant, owned.data(), owned.size());
    }

    JNIEXPORT jobjectArray JNICALL Java_io_github_leawind_luau_internal_jni_NativeBindings_debugThreads(JNIEnv* env, jclass, jlong handle)
    {
        using namespace leawind::luau;
        return guardNativeCall<jobjectArray>(
            env,
            [&]()
            {
                return debugThreadsImpl(env, handle);
            }
        );
    }

    JNIEXPORT jint JNICALL Java_io_github_leawind_luau_internal_jni_NativeBindings_debugStackDepth(JNIEnv* env, jclass, jlong handle, jlong threadId)
    {
        using namespace leawind::luau;
        try
        {
            return debugStackDepthImpl(env, handle, threadId);
        }
        catch (const std::exception& exception)
        {
            if (!env->ExceptionCheck())
                throwNativeException(env, std::string("Native Luau failure: ") + exception.what());
        }
        catch (...)
        {
            if (!env->ExceptionCheck())
                throwNativeException(env, "Unknown native Luau failure");
        }
        return -1;
    }

    JNIEXPORT jobject JNICALL
    Java_io_github_leawind_luau_internal_jni_NativeBindings_debugFrameInfo(JNIEnv* env, jclass, jlong handle, jlong threadId, jint level)
    {
        using namespace leawind::luau;
        return guardNativeCall<jobject>(
            env,
            [&]()
            {
                return debugFrameInfoImpl(env, handle, threadId, level);
            }
        );
    }

    JNIEXPORT jobject JNICALL
    Java_io_github_leawind_luau_internal_jni_NativeBindings_debugLocal(JNIEnv* env, jclass, jlong handle, jlong threadId, jint level, jint index)
    {
        using namespace leawind::luau;
        return guardNativeCall<jobject>(
            env,
            [&]()
            {
                return debugVariableImpl(env, handle, threadId, level, index, false);
            }
        );
    }

    JNIEXPORT jobject JNICALL
    Java_io_github_leawind_luau_internal_jni_NativeBindings_debugArgument(JNIEnv* env, jclass, jlong handle, jlong threadId, jint level, jint index)
    {
        using namespace leawind::luau;
        return guardNativeCall<jobject>(
            env,
            [&]()
            {
                return debugVariableImpl(env, handle, threadId, level, index, true);
            }
        );
    }

    JNIEXPORT jbyteArray JNICALL Java_io_github_leawind_luau_internal_jni_NativeBindings_debugSetLocal(
        JNIEnv* env,
        jclass,
        jlong handle,
        jlong threadId,
        jint level,
        jint index,
        jobject value
    )
    {
        using namespace leawind::luau;
        try
        {
            return debugSetLocalImpl(env, handle, threadId, level, index, value);
        }
        catch (const std::exception& exception)
        {
            if (!env->ExceptionCheck())
                throwNativeException(env, std::string("Native Luau failure: ") + exception.what());
        }
        catch (...)
        {
            if (!env->ExceptionCheck())
                throwNativeException(env, "Unknown native Luau failure");
        }
        return nullptr;
    }

    JNIEXPORT jobject JNICALL
    Java_io_github_leawind_luau_internal_jni_NativeBindings_debugUpvalue(JNIEnv* env, jclass, jlong handle, jlong functionHandle, jint index)
    {
        using namespace leawind::luau;
        return guardNativeCall<jobject>(
            env,
            [&]()
            {
                return debugUpvalueImpl(env, handle, functionHandle, index);
            }
        );
    }

    JNIEXPORT jbyteArray JNICALL Java_io_github_leawind_luau_internal_jni_NativeBindings_debugSetUpvalue(
        JNIEnv* env,
        jclass,
        jlong handle,
        jlong functionHandle,
        jint index,
        jobject value
    )
    {
        using namespace leawind::luau;
        try
        {
            return debugSetUpvalueImpl(env, handle, functionHandle, index, value);
        }
        catch (const std::exception& exception)
        {
            if (!env->ExceptionCheck())
                throwNativeException(env, std::string("Native Luau failure: ") + exception.what());
        }
        catch (...)
        {
            if (!env->ExceptionCheck())
                throwNativeException(env, "Unknown native Luau failure");
        }
        return nullptr;
    }

    JNIEXPORT jbyteArray JNICALL Java_io_github_leawind_luau_internal_jni_NativeBindings_debugTrace(JNIEnv* env, jclass, jlong handle, jlong threadId)
    {
        using namespace leawind::luau;
        return guardNativeCall<jbyteArray>(
            env,
            [&]()
            {
                return debugTraceImpl(env, handle, threadId);
            }
        );
    }

    JNIEXPORT jint JNICALL Java_io_github_leawind_luau_internal_jni_NativeBindings_debugBreakpoint(
        JNIEnv* env,
        jclass,
        jlong handle,
        jlong functionHandle,
        jint line,
        jboolean enabled
    )
    {
        using namespace leawind::luau;
        try
        {
            return debugBreakpointImpl(env, handle, functionHandle, line, enabled);
        }
        catch (const std::exception& exception)
        {
            if (!env->ExceptionCheck())
                throwNativeException(env, std::string("Native Luau failure: ") + exception.what());
        }
        catch (...)
        {
            if (!env->ExceptionCheck())
                throwNativeException(env, "Unknown native Luau failure");
        }
        return -1;
    }

    JNIEXPORT jint JNICALL
    Java_io_github_leawind_luau_internal_jni_NativeBindings_debugAtBreakpoint(JNIEnv* env, jclass, jlong handle, jlong threadId)
    {
        using namespace leawind::luau;
        try
        {
            return debugAtBreakpointImpl(env, handle, threadId);
        }
        catch (const std::exception& exception)
        {
            if (!env->ExceptionCheck())
                throwNativeException(env, std::string("Native Luau failure: ") + exception.what());
        }
        catch (...)
        {
            if (!env->ExceptionCheck())
                throwNativeException(env, "Unknown native Luau failure");
        }
        return 0;
    }

    JNIEXPORT void JNICALL
    Java_io_github_leawind_luau_internal_jni_NativeBindings_debugSingleStep(JNIEnv* env, jclass, jlong handle, jlong threadId, jboolean enabled)
    {
        using namespace leawind::luau;
        try
        {
            debugSingleStepImpl(env, handle, threadId, enabled);
        }
        catch (const std::exception& exception)
        {
            if (!env->ExceptionCheck())
                throwNativeException(env, std::string("Native Luau failure: ") + exception.what());
        }
        catch (...)
        {
            if (!env->ExceptionCheck())
                throwNativeException(env, "Unknown native Luau failure");
        }
    }

    JNIEXPORT void JNICALL
    Java_io_github_leawind_luau_internal_jni_NativeBindings_debugCallHook(JNIEnv* env, jclass, jlong handle, jlong threadId, jobject dispatch)
    {
        using namespace leawind::luau;
        try
        {
            debugCallHookImpl(env, handle, threadId, dispatch);
        }
        catch (const std::exception& exception)
        {
            if (!env->ExceptionCheck())
                throwNativeException(env, std::string("Native Luau failure: ") + exception.what());
        }
        catch (...)
        {
            if (!env->ExceptionCheck())
                throwNativeException(env, "Unknown native Luau failure");
        }
    }

    JNIEXPORT jobjectArray JNICALL
    Java_io_github_leawind_luau_internal_jni_NativeBindings_coverage(JNIEnv* env, jclass, jlong handle, jbyteArray moduleNameUtf8)
    {
        using namespace leawind::luau;
        return guardNativeCall<jobjectArray>(
            env,
            [&]()
            {
                return coverageImpl(env, handle, moduleNameUtf8);
            }
        );
    }

    JNIEXPORT jbyteArray JNICALL
    Java_io_github_leawind_luau_internal_jni_NativeBindings_bufferBytes(JNIEnv* env, jclass, jlong handle, jlong referenceId)
    {
        using namespace leawind::luau;
        return guardNativeCall<jbyteArray>(
            env,
            [&]()
            {
                return bufferBytesImpl(env, handle, referenceId);
            }
        );
    }

    JNIEXPORT void JNICALL Java_io_github_leawind_luau_internal_jni_NativeBindings_bufferWrite(
        JNIEnv* env,
        jclass,
        jlong handle,
        jlong referenceId,
        jint offset,
        jbyteArray source
    )
    {
        using namespace leawind::luau;
        try
        {
            bufferWriteImpl(env, handle, referenceId, offset, source);
        }
        catch (const std::exception& exception)
        {
            if (!env->ExceptionCheck())
                throwNativeException(env, std::string("Native Luau failure: ") + exception.what());
        }
        catch (...)
        {
            if (!env->ExceptionCheck())
                throwNativeException(env, "Unknown native Luau failure");
        }
    }

    JNIEXPORT jobjectArray JNICALL
    Java_io_github_leawind_luau_internal_jni_NativeBindings_coverageReference(JNIEnv* env, jclass, jlong handle, jlong referenceId)
    {
        using namespace leawind::luau;
        return guardNativeCall<jobjectArray>(
            env,
            [&]()
            {
                return coverageReferenceImpl(env, handle, referenceId);
            }
        );
    }
}
