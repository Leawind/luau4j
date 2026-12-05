package io.github.leawind.luau4j.v1.api.compile;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

/** The ids a member type callback may return are the upstream {@code LuauBytecodeType} values. */
class LibraryMemberTypeCallbackTest {
  @Test
  void theTypeIdsMatchTheUpstreamValues() {
    assertEquals(0, LibraryMemberTypeCallback.LBC_TYPE_NIL);
    assertEquals(1, LibraryMemberTypeCallback.LBC_TYPE_BOOLEAN);
    assertEquals(2, LibraryMemberTypeCallback.LBC_TYPE_NUMBER);
    assertEquals(3, LibraryMemberTypeCallback.LBC_TYPE_STRING);
    assertEquals(4, LibraryMemberTypeCallback.LBC_TYPE_TABLE);
    assertEquals(5, LibraryMemberTypeCallback.LBC_TYPE_FUNCTION);
    assertEquals(6, LibraryMemberTypeCallback.LBC_TYPE_THREAD);
    assertEquals(7, LibraryMemberTypeCallback.LBC_TYPE_USERDATA);
    assertEquals(8, LibraryMemberTypeCallback.LBC_TYPE_VECTOR);
    assertEquals(9, LibraryMemberTypeCallback.LBC_TYPE_BUFFER);
    // Upstream keeps the retired integer type in its numbering, so the class and object ids follow
    // it rather than occupying 10 and 11.
    assertEquals(10, LibraryMemberTypeCallback.LBC_TYPE_INTEGER_DEPRECATED);
    assertEquals(11, LibraryMemberTypeCallback.LBC_TYPE_CLASS);
    assertEquals(12, LibraryMemberTypeCallback.LBC_TYPE_OBJECT);
    assertEquals(15, LibraryMemberTypeCallback.LBC_TYPE_ANY);
    assertEquals(64, LibraryMemberTypeCallback.LBC_TYPE_TAGGED_USERDATA_BASE);
    assertEquals(96, LibraryMemberTypeCallback.LBC_TYPE_TAGGED_USERDATA_END);
    assertEquals(128, LibraryMemberTypeCallback.LBC_TYPE_OPTIONAL_BIT);
    assertEquals(256, LibraryMemberTypeCallback.LBC_TYPE_INVALID);
  }
}
