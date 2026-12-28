package org.retrolang.impl;

import java.lang.invoke.VarHandle;
import org.retrolang.code.Op;
import org.retrolang.util.ArrayUtil;

/// A statics-only class that defines Ops for working with arrays.
public class ArrayOps {

  static final Op INT_FROM_BYTES_OP =
      Op.forMethodHandle("int[]", ArrayUtil.BYTES_AS_INTS.toMethodHandle(VarHandle.AccessMode.GET))
          .build();

  static final Op SET_BYTES_FROM_INT_OP =
      Op.forMethodHandle(
              "setInt[]", ArrayUtil.BYTES_AS_INTS.toMethodHandle(VarHandle.AccessMode.SET))
          .build();

  static final Op DOUBLE_FROM_BYTES_OP =
      Op.forMethodHandle(
              "double[]", ArrayUtil.BYTES_AS_DOUBLES.toMethodHandle(VarHandle.AccessMode.GET))
          .build();

  static final Op SET_BYTES_FROM_DOUBLE_OP =
      Op.forMethodHandle(
              "setDouble[]", ArrayUtil.BYTES_AS_DOUBLES.toMethodHandle(VarHandle.AccessMode.SET))
          .build();

  static final Op BYTES_FILL_B =
      Op.forMethod(ArrayUtil.class, "bytesFillB", byte[].class, int.class, int.class, int.class)
          .build();
  static final Op BYTES_FILL_I =
      Op.forMethod(ArrayUtil.class, "bytesFillI", byte[].class, int.class, int.class, int.class)
          .build();
  static final Op BYTES_FILL_D =
      Op.forMethod(ArrayUtil.class, "bytesFillD", byte[].class, int.class, int.class, double.class)
          .build();

  static final Op TAKE_OBJECT =
      RcOp.forRcMethod(ArrayOps.class, "takeObject", Object[].class, int.class).build();

  @RC.Out
  public static Object takeObject(Object[] array, int index) {
    Object result = array[index];
    array[index] = null;
    return result;
  }

  private ArrayOps() {}
}
