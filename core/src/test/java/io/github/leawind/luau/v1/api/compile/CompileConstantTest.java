package io.github.leawind.luau.v1.api.compile;

import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

class CompileConstantTest {
  @Test
  void rejectsUseOutsideACompilationCallback() {
    CompileConstant constant = new CompileConstant(1);

    assertThrows(IllegalStateException.class, constant::nil);
    assertThrows(IllegalStateException.class, () -> constant.booleanValue(true));
    assertThrows(IllegalStateException.class, () -> constant.number(1.5));
    assertThrows(IllegalStateException.class, () -> constant.vector(1, 2, 3, 4));
    assertThrows(IllegalStateException.class, () -> constant.vectord(1, 2, 3, 4));
    assertThrows(IllegalStateException.class, () -> constant.string("value"));
  }

  @Test
  void rejectsANullString() {
    assertThrows(NullPointerException.class, () -> new CompileConstant(1).string(null));
  }
}
