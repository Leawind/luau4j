package io.github.leawind.luau4j.v1.api.compile;

/**
 * Supplies the type of a member of a global library while a program compiles.
 *
 * <p>The compiler calls this for a {@code library.member} expression it cannot resolve itself when
 * the compilation enables type information, and the returned value is recorded in the emitted type
 * tables for native code generation. The ids are the upstream {@code LuauBytecodeType} values, so
 * the constants on this interface are exactly the values a member can return.
 *
 * <p>A class or object type is a tagged userdata type: the id is {@link
 * #LBC_TYPE_TAGGED_USERDATA_BASE} plus the tag of the userdata, and {@link #LBC_TYPE_OPTIONAL_BIT}
 * is added when the member may be nil. {@link #LBC_TYPE_CLASS} and {@link #LBC_TYPE_OBJECT} are the
 * untagged forms of the same two kinds.
 *
 * <p>The callback runs on the thread that compiles, may be called many times for one compilation
 * and must return {@link #LBC_TYPE_ANY} for a member it does not know. A callback that throws
 * aborts the compilation and the exception reaches the caller of {@code compile}.
 */
@FunctionalInterface
public interface LibraryMemberTypeCallback {
  /** {@code LBC_TYPE_NIL}: the member is nil. */
  int LBC_TYPE_NIL = 0;

  /** {@code LBC_TYPE_BOOLEAN}: the member is a boolean. */
  int LBC_TYPE_BOOLEAN = 1;

  /** {@code LBC_TYPE_NUMBER}: the member is a number. */
  int LBC_TYPE_NUMBER = 2;

  /** {@code LBC_TYPE_STRING}: the member is a string. */
  int LBC_TYPE_STRING = 3;

  /** {@code LBC_TYPE_TABLE}: the member is a table. */
  int LBC_TYPE_TABLE = 4;

  /** {@code LBC_TYPE_FUNCTION}: the member is a function. */
  int LBC_TYPE_FUNCTION = 5;

  /** {@code LBC_TYPE_THREAD}: the member is a coroutine. */
  int LBC_TYPE_THREAD = 6;

  /** {@code LBC_TYPE_USERDATA}: the member is full userdata. */
  int LBC_TYPE_USERDATA = 7;

  /** {@code LBC_TYPE_VECTOR}: the member is a vector. */
  int LBC_TYPE_VECTOR = 8;

  /** {@code LBC_TYPE_BUFFER}: the member is a buffer. */
  int LBC_TYPE_BUFFER = 9;

  /** {@code LBC_TYPE_INTEGER_DEPRECATED}: integers are no longer supported upstream. */
  int LBC_TYPE_INTEGER_DEPRECATED = 10;

  /** {@code LBC_TYPE_CLASS}: the member is an untagged userdata class. */
  int LBC_TYPE_CLASS = 11;

  /** {@code LBC_TYPE_OBJECT}: the member is an untagged userdata object. */
  int LBC_TYPE_OBJECT = 12;

  /** {@code LBC_TYPE_ANY}: the member type is not known, which is the default answer. */
  int LBC_TYPE_ANY = 15;

  /** {@code LBC_TYPE_TAGGED_USERDATA_BASE}: the lowest tagged userdata type id. */
  int LBC_TYPE_TAGGED_USERDATA_BASE = 64;

  /** {@code LBC_TYPE_TAGGED_USERDATA_END}: one past the highest tagged userdata type id. */
  int LBC_TYPE_TAGGED_USERDATA_END = 96;

  /** {@code LBC_TYPE_OPTIONAL_BIT}: added to a type id to make it optional. */
  int LBC_TYPE_OPTIONAL_BIT = 128;

  /** {@code LBC_TYPE_INVALID}: a type id the compiler does not recognize. */
  int LBC_TYPE_INVALID = 256;

  /**
   * Returns the type of one library member.
   *
   * @param library the global name of the library
   * @param member the member name inside that library
   * @return one of the {@code LBC_TYPE_*} ids, or {@link #LBC_TYPE_ANY} when unknown
   */
  int apply(String library, String member);
}
