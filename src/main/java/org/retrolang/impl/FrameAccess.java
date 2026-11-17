/*
 * Copyright 2026 The Retrospect Authors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.retrolang.impl;

import com.google.common.collect.ImmutableList;
import java.util.ArrayList;
import java.util.List;
import org.retrolang.code.Block;
import org.retrolang.code.CodeValue;
import org.retrolang.code.Op;
import org.retrolang.code.Register;
import org.retrolang.code.ValueInfo;
import org.retrolang.util.ArrayUtil;
import org.retrolang.util.SizeOf;

/// A FrameAccess provides a general interface for creating, reading, and writing individual fields
/// of a Frame instance.
///
/// The simplest FrameAccess instances are simply a wrapper around a [FrameClass], providing direct
/// access to its fields.
///
/// If more fields are required than any of the available Frame subclasses provide, a FrameAccess
/// can be configured to allocate a `byte[]` and/or `Object[]` (each occupying one of the Frame's
/// pointer fields); this allows us to create a FrameAccess with any number of fields of any types.
///
/// If [#byteArraySize] is zero, all numeric fields are stored in `i0` and/or the `j` (long) fields.
/// If [#byteArraySize] is non-zero, all numeric fields are stored in a `byte[]` in `x0`. If
/// [#objArraySize] is zero, all pointer fields are stored in the `x` (Object) fields. If
/// [#objArraySize] is non-zero, as many pointer fields as possible are stored in the `x` (Object)
/// fields, and the remainder are stored in an `Object[]` in `x0` (if `byteArraySize` is zero) or
/// `x1` (if `byteArraySize` is non-zero).
///
/// [#extraInt] affects the mapping from the indices passed to numeric accessors ([#getB], [#getI],
/// etc.) to the numeric fields (and so is only used when [#byteArraySize] is zero); see
/// [#iOffsetToIndex] for details.
///
/// [#ptrOffset] is the number of pointer fields reserved for the `byte[]` and/or `Object[]`
/// extensions (i.e. it is zero if both [#byteArraySize] and [#objArraySize] are zero, one if
/// exactly one of them is non-zero, or two if both are non-zero).
public record FrameAccess(
    FrameClass frameClass,
    int byteArraySize,
    int objArraySize,
    int byteSize,
    int extraInt,
    int ptrOffset) {

  /// Returns the `byte[]` used for storing the given frame's numeric fields; `f` must have been
  /// created by this FrameAccess.
  private byte[] getByteArray(Frame f) {
    assert byteArraySize != 0;
    return (byte[]) FrameClass.getPtr(f, 0);
  }

  /// Returns the `Object[]` used for storing the given frame's additional pointer fields; `f` must
  /// have been created by this FrameAccess.
  private Object[] getObjArray(Frame f) {
    assert objArraySize != 0;
    return (Object[]) FrameClass.getPtr(f, ptrOffset - 1);
  }

  /// Returns a CodeValue equivalent to calling [#getByteArray(Frame)] at runtime.
  private CodeValue getByteArray(CodeValue f) {
    assert byteArraySize != 0;
    return frameClass.getPtr(f, 0);
  }

  /// Returns a CodeValue equivalent to calling [#getObjArray(Frame)] at runtime.
  private CodeValue getObjArray(CodeValue f) {
    assert objArraySize != 0;
    return frameClass.getPtr(f, ptrOffset - 1);
  }

  /// Returns a FrameAccess that uses the same FrameClass as this one, but with (possibly) different
  /// values for [#byteArraySize], [#objArraySize], and [#extraInt].
  ///
  /// If `varAllocator` is null, `extraInt` will be unchanged; otherwise it will be determined based
  /// on the VarAllocator's first available int.
  FrameAccess withParams(
      int byteArraySize, int objArraySize, RecordLayout.VarAllocator varAllocator) {
    // This method is only called on the instances of FrameAccess in BY_INT_AND_PTRS, which have
    // no overflow arrays.
    assert this.byteArraySize == 0 && this.objArraySize == 0;
    int extraInt;
    if (varAllocator == null) {
      extraInt = this.extraInt;
    } else if (RecordLayout.VarAllocator.D_OFFSET == 0) {
      // If this FrameClass has an `i0` field and the VarAllocator has allocated the lower half of
      // a double but not the upper half, we can store the lower half in `i0` and renumber any
      // following doubles accordingly.
      //
      // If it has no `i0` field, set `extraInt` high enough that no index adjust will happen.
      extraInt =
          (frameClass.intField() == null) ? varAllocator.nextDouble() : varAllocator.nextInt() & ~7;
    } else {
      // If this FrameClass has an `i0` field, use it to store the unaligned int at offset 0.
      //
      // If it has no `i0` field, store the unaligned int in the first available double half
      // (subtracting RecordLayout.VarAllocator.D_OFFSET from that offset since this will be
      // interpreted relative to the first double).
      extraInt = (frameClass.intField() == null) ? varAllocator.nextInt() - 4 : -4;
    }
    if (byteArraySize == 0 && objArraySize == 0 && this.extraInt == extraInt) {
      return this;
    }
    long byteSize = frameClass.byteSize();
    int ptrOffset = 0;
    if (byteArraySize != 0) {
      byteSize += SizeOf.array(byteArraySize, SizeOf.BYTE);
      ptrOffset++;
    }
    if (objArraySize != 0) {
      byteSize += SizeOf.array(objArraySize, SizeOf.PTR);
      ptrOffset++;
    }
    return new FrameAccess(
        frameClass, byteArraySize, objArraySize, Math.toIntExact(byteSize), extraInt, ptrOffset);
  }

  /// Returns a new Frame instance using this FrameAccess.
  @RC.Out
  Frame alloc(Allocator allocator) {
    // TODO: investigate adding a free list to MemoryHelper, as we currently do for arrays
    Frame result = FrameClass.alloc(allocator, frameClass.index());
    if (byteArraySize != 0) {
      FrameClass.setPtr(result, 0, allocator.allocByteArray(byteArraySize));
    }
    if (objArraySize != 0) {
      FrameClass.setPtr(result, ptrOffset - 1, allocator.allocObjectArray(objArraySize));
    }
    return result;
  }

  private static final Op INT_SET_B =
      Op.forMethod(FrameAccess.class, "intSetB", int.class, int.class, int.class)
          .withConstSimplifier()
          .build();

  private static final Op LONG_SET_B =
      Op.forMethod(FrameAccess.class, "longSetB", long.class, int.class, int.class)
          .withConstSimplifier()
          .build();

  private static final Op LONG_SET_LOWER =
      Op.forMethod(FrameAccess.class, "longSetLower", long.class, int.class)
          .withConstSimplifier()
          .build();

  private static final Op LONG_SET_UPPER =
      Op.forMethod(FrameAccess.class, "longSetUpper", long.class, int.class)
          .withConstSimplifier()
          .build();

  /// Replaces one byte of an int and returns the result.
  public static int intSetB(int base, int shift, int value) {
    assert (value & ~255) == 0;
    return (base & ~(0xff << shift)) | (value << shift);
  }

  /// Replaces one byte of a long and returns the result.
  public static long longSetB(long base, int shift, int value) {
    assert (value & ~255) == 0;
    return (base & ~(0xffL << shift)) | (((long) value) << shift);
  }

  private static final long INT_MASK = 0xffffffffL;

  /// Replaces the lower half of a long and returns the result.
  public static long longSetLower(long base, int value) {
    return (base & ~INT_MASK) | (INT_MASK & value);
  }

  /// Replaces the upper half of a long and returns the result.
  public static long longSetUpper(long base, int value) {
    return (base & INT_MASK) | (((long) value) << 32);
  }

  /// Given the offset passed to [#getI] or [#setI] for a FrameAccess with zero [#byteArraySize],
  /// determines which field is being used to store the specified int.
  ///
  /// Returns
  /// * -1 if it is stored in `i0`,
  /// * 0 if it is stored in the lower half of `j0`,
  /// * 1 if it is stored in the upper half of `j0`,
  /// * 2 if it is stored in the lower half of `j1`, etc.
  ///
  /// If [RecordLayout.VarAllocator#D_OFFSET] is zero and [#frameClass] has an `i0` field, then
  /// [#extraInt] identifies the lower half of a double whose upper half is never used, and so the
  /// lower half can be stored in the `i0` field.
  ///
  /// If [RecordLayout.VarAllocator#D_OFFSET] is zero and [#frameClass] has no `i0` field, then
  /// [#extraInt] is greater than any valid int offset.
  ///
  /// If [RecordLayout.VarAllocator#D_OFFSET] is non-zero and [#frameClass] has an `i0` field, then
  /// [#extraInt] is -4 (so the int with index 0, which does not overlap any double, is stored in
  /// `i0`).
  ///
  /// If [RecordLayout.VarAllocator#D_OFFSET] is non-zero and [#frameClass] has no `i0` field, then
  /// [#extraInt] identifies an unused half of a double that can be used to store the int with
  /// offset 0.
  private int iOffsetToIndex(int offset) {
    assert offset >= 0 && (offset & 3) == 0;
    if (RecordLayout.VarAllocator.D_OFFSET == 0) {
      if (offset == extraInt) {
        return -1;
      }
      assert offset != (extraInt + 4);
    } else {
      offset = (offset == 0) ? extraInt : offset - 4;
    }
    return offset >> 2;
  }

  /// Given the offset passed to [#getD] or [#setD] for a FrameAccess with zero [#byteArraySize],
  /// determines which `j` field is being used to store the specified double.
  private int dOffsetToIndex(int offset) {
    assert offset >= 0 && (offset & 7) == RecordLayout.VarAllocator.D_OFFSET;
    // A double should never overlap the extraInt
    assert (offset + 8 <= extraInt) || offset > extraInt;
    // If are we using the `i0` field to store the lower half of a double because the upper half
    // was unused, any following doubles will be moved down.
    if (RecordLayout.VarAllocator.D_OFFSET == 0 && offset > extraInt) {
      offset -= 8;
    }
    return offset >> 3;
  }

  /// Returns the unsigned byte at the specified offset in the given frame, which must have been
  /// created by this FrameAccess.
  int getB(Frame f, int offset) {
    if (byteArraySize != 0) {
      return ArrayUtil.bytesGetB(getByteArray(f), offset);
    } else {
      int shift = (offset & 3) * 8;
      int i = iOffsetToIndex(offset & ~3);
      if (i < 0) {
        int i0 = FrameClass.getInt(f);
        return (i0 >> shift) & 255;
      } else {
        shift += (i & 1) * 32;
        int n = i >> 1;
        long jn = FrameClass.getLong(f, n);
        return (int) (jn >> shift) & 255;
      }
    }
  }

  /// Sets the byte at the specified offset in the given frame, which must have been created by this
  /// FrameAccess.
  ///
  /// `value` must be in `0..255`.
  void setB(Frame f, int offset, int value) {
    assert value >= 0 && value < 256;
    if (byteArraySize != 0) {
      ArrayUtil.bytesSetB(getByteArray(f), offset, value);
    } else {
      int shift = (offset & 3) * 8;
      int i = iOffsetToIndex(offset & ~3);
      if (i < 0) {
        int i0 = FrameClass.getInt(f);
        i0 = intSetB(i0, shift, value);
        FrameClass.setInt(f, i0);
      } else {
        shift += (i & 1) * 32;
        int n = i >> 1;
        long jn = FrameClass.getLong(f, n);
        jn = longSetB(jn, shift, value);
        FrameClass.setLong(f, n, jn);
      }
    }
  }

  /// Returns the int at the specified offset in the given frame, which must have been created by
  /// this FrameAccess.
  int getI(Frame f, int offset) {
    if (byteArraySize != 0) {
      return ArrayUtil.bytesGetIAtOffset(getByteArray(f), offset);
    } else {
      int i = iOffsetToIndex(offset);
      if (i < 0) {
        return FrameClass.getInt(f);
      } else {
        int n = i >> 1;
        long jn = FrameClass.getLong(f, n);
        int shift = (i & 1) * 32;
        return (int) (jn >> shift);
      }
    }
  }

  /// Sets the int at the specified position in the given frame, which must have been created by
  /// this FrameAccess.
  void setI(Frame f, int offset, int value) {
    if (byteArraySize != 0) {
      ArrayUtil.bytesSetIAtOffset(getByteArray(f), offset, value);
    } else {
      int i = iOffsetToIndex(offset);
      if (i < 0) {
        FrameClass.setInt(f, value);
      } else {
        int n = i >> 1;
        long jn = FrameClass.getLong(f, n);
        jn = ((i & 1) == 0) ? longSetLower(jn, value) : longSetUpper(jn, value);
        FrameClass.setLong(f, n, jn);
      }
    }
  }

  /// Returns the double at the specified position in the given frame, which must have been created
  /// by this FrameAccess.
  double getD(Frame f, int offset) {
    if (byteArraySize != 0) {
      return ArrayUtil.bytesGetDAtOffset(getByteArray(f), offset);
    } else {
      int i = dOffsetToIndex(offset);
      return Double.longBitsToDouble(FrameClass.getLong(f, i));
    }
  }

  /// Sets the double at the specified position in the given frame, which must have been created by
  /// this FrameAccess.
  void setD(Frame f, int index, double value) {
    assert !Double.isNaN(value);
    if (byteArraySize != 0) {
      ArrayUtil.bytesSetDAtOffset(getByteArray(f), index, value);
    } else {
      index = dOffsetToIndex(index);
      FrameClass.setLong(f, index, Double.doubleToRawLongBits(value));
    }
  }

  /// Returns the pointer at the specified position in the given frame, which must have been created
  /// by this FrameAccess.
  Object getX(Frame f, int index) {
    index += ptrOffset;
    int arrayPos = index - frameClass.ptrFields().size();
    if (arrayPos >= 0) {
      return getObjArray(f)[arrayPos];
    } else {
      return FrameClass.getPtr(f, index);
    }
  }

  /// Returns the same value as [#getX], but cast to a Value. Handles frame replacement.
  Value getValue(Frame f, int index) {
    index += ptrOffset;
    int arrayPos = index - frameClass.ptrFields().size();
    if (arrayPos >= 0) {
      return Value.fromArray(getObjArray(f), arrayPos);
    } else {
      return frameClass.getValue(f, index);
    }
  }

  /// Sets the pointer at the specified position in the given frame, which must have been created by
  /// this FrameAccess.
  void setX(Frame f, int index, @RC.In Object value) {
    index += ptrOffset;
    int arrayPos = index - frameClass.ptrFields().size();
    if (arrayPos >= 0) {
      getObjArray(f)[arrayPos] = value;
    } else {
      FrameClass.setPtr(f, index, value);
    }
  }

  /// Returns the same value as [#getX], but also sets it to null.
  @RC.Out
  Object takeX(Frame f, int index) {
    index += ptrOffset;
    int arrayPos = index - frameClass.ptrFields().size();
    if (arrayPos >= 0) {
      return ArrayOps.takeObject(getObjArray(f), arrayPos);
    } else {
      Object result = FrameClass.getPtr(f, index);
      if (result != null) {
        FrameClass.setPtr(f, index, null);
      }
      return result;
    }
  }

  /// Returns a CodeValue that calls [#alloc(Allocator)] on this FrameClass.
  CodeValue alloc(Register tstate) {
    CodeValue result = frameClass.alloc().result(tstate);
    if (byteArraySize != 0) {
      CodeValue byteArray = TState.ALLOC_BYTE_ARRAY_OP.result(tstate, CodeValue.of(byteArraySize));
      result = frameClass.ptrFields().get(0).setAndReturn().result(result, byteArray);
    }
    if (objArraySize != 0) {
      CodeValue objArray = TState.ALLOC_OBJ_ARRAY_OP.result(tstate, CodeValue.of(objArraySize));
      result = frameClass.ptrFields().get(ptrOffset - 1).setAndReturn().result(result, objArray);
    }
    return result;
  }

  /// Returns a CodeValue equivalent to calling [#getB(Frame, int)] at runtime.
  CodeValue getB(CodeValue f, int offset) {
    return getB(f, offset, null);
  }

  private static final CodeValue UINT8_MASK = CodeValue.of(255);

  /// Returns a CodeValue equivalent to calling [#getB(Frame, int)] at runtime.
  CodeValue getB(CodeValue f, int offset, ValueInfo infoOverride) {
    if (byteArraySize != 0) {
      return Op.UINT8_ARRAY_ELEMENT.resultWithInfo(
          infoOverride, getByteArray(f), CodeValue.of(offset));
    } else {
      CodeValue result;
      int shift = (offset & 3) * 8;
      int i = iOffsetToIndex(offset & ~3);
      if (i < 0) {
        result = frameClass.getInt(f);
        if (shift != 0) {
          result = Op.SHIFT_RIGHT_INT.result(result, CodeValue.of(shift));
        }
      } else {
        shift += (i & 1) * 32;
        int n = i >> 1;
        result = frameClass.getLong(f, n);
        if (shift != 0) {
          result = Op.SHIFT_RIGHT_LONG.result(result, CodeValue.of(shift));
        }
        result = Op.LONG_TO_INT.result(result);
      }
      return Op.BIT_AND_INTS.resultWithInfo(infoOverride, result, UINT8_MASK);
    }
  }

  /// Returns a Block equivalent to calling [#setB(Frame, int, int)] at runtime.
  Block setB(CodeValue f, int offset, CodeValue value) {
    if (byteArraySize != 0) {
      return Op.SET_UINT8_ARRAY_ELEMENT.block(getByteArray(f), CodeValue.of(offset), value);
    } else {
      int shift = (offset & 3) * 8;
      int i = iOffsetToIndex(offset & ~3);
      if (i < 0) {
        CodeValue i0 = frameClass.getInt(f);
        i0 = INT_SET_B.result(i0, CodeValue.of(shift), value);
        return frameClass.setInt(f, i0);
      } else {
        shift += (i & 1) * 32;
        int n = i >> 1;
        CodeValue jn = frameClass.getLong(f, n);
        jn = LONG_SET_B.result(jn, CodeValue.of(shift), value);
        return frameClass.setLong(f, n, jn);
      }
    }
  }

  /// Returns a CodeValue equivalent to calling [#getI(Frame, int)] at runtime.
  CodeValue getI(CodeValue f, int offset) {
    return getI(f, offset, null);
  }

  /// Returns a CodeValue equivalent to calling [#getI(Frame, int)] at runtime.
  CodeValue getI(CodeValue f, int offset, ValueInfo infoOverride) {
    if (byteArraySize != 0) {
      return ArrayOps.INT_FROM_BYTES_OP.resultWithInfo(
          infoOverride, getByteArray(f), CodeValue.of(offset));
    } else {
      int i = iOffsetToIndex(offset);
      if (i < 0) {
        return frameClass.getInt(f, infoOverride);
      } else {
        int n = i >> 1;
        CodeValue result = frameClass.getLong(f, n);
        if ((i & 1) != 0) {
          result = Op.SHIFT_RIGHT_LONG.result(result, CodeValue.of(32));
        }
        return Op.LONG_TO_INT.resultWithInfo(infoOverride, result);
      }
    }
  }

  /// Returns a Block equivalent to calling [#setI(Frame, int, int)] at runtime.
  Block setI(CodeValue f, int offset, CodeValue value) {
    if (byteArraySize != 0) {
      return ArrayOps.SET_BYTES_FROM_INT_OP.block(getByteArray(f), CodeValue.of(offset), value);
    } else {
      int i = iOffsetToIndex(offset);
      if (i < 0) {
        return frameClass.setInt(f, value);
      } else {
        int n = i >> 1;
        CodeValue jn = frameClass.getLong(f, n);
        jn = (((i & 1) == 0) ? LONG_SET_LOWER : LONG_SET_UPPER).result(jn, value);
        return frameClass.setLong(f, n, jn);
      }
    }
  }

  private static final Op LONG_BITS_TO_DOUBLE =
      Op.forMethod(Double.class, "longBitsToDouble", long.class).withConstSimplifier().build();

  private static final Op DOUBLE_TO_RAW_LONG_BITS =
      Op.forMethod(Double.class, "doubleToRawLongBits", double.class).withConstSimplifier().build();

  /// Returns a CodeValue equivalent to calling [#getD(Frame, int)] at runtime.
  CodeValue getD(CodeValue f, int offset) {
    if (byteArraySize != 0) {
      return ArrayOps.DOUBLE_FROM_BYTES_OP.result(getByteArray(f), CodeValue.of(offset));
    } else {
      int i = dOffsetToIndex(offset);
      return LONG_BITS_TO_DOUBLE.result(frameClass.getLong(f, i));
    }
  }

  /// Returns a Block equivalent to calling [#setD(Frame, int, double)] at runtime.
  Block setD(CodeValue f, int offset, CodeValue value) {
    if (byteArraySize != 0) {
      return ArrayOps.SET_BYTES_FROM_DOUBLE_OP.block(getByteArray(f), CodeValue.of(offset), value);
    } else {
      int i = dOffsetToIndex(offset);
      return frameClass.setLong(f, i, DOUBLE_TO_RAW_LONG_BITS.result(value));
    }
  }

  /// Returns a CodeValue equivalent to calling [#getX(Frame, int)] at runtime.
  CodeValue getX(CodeValue f, int index) {
    index += ptrOffset;
    int arrayPos = index - frameClass.ptrFields().size();
    if (arrayPos >= 0) {
      return Op.OBJ_ARRAY_ELEMENT.result(getObjArray(f), CodeValue.of(arrayPos));
    } else {
      return frameClass.getPtr(f, index);
    }
  }

  /// Returns a CodeValue equivalent to calling [#getValue(Frame, int)] at runtime.
  CodeValue getValue(CodeValue f, int index) {
    index += ptrOffset;
    int arrayPos = index - frameClass.ptrFields().size();
    if (arrayPos >= 0) {
      return Value.FROM_ARRAY_OP.result(getObjArray(f), CodeValue.of(arrayPos));
    } else {
      return frameClass.getValue(f, index);
    }
  }

  /// Returns a Block equivalent to calling [#setX(Frame, int, Object)] at runtime.
  Block setX(CodeValue f, int index, CodeValue value) {
    index += ptrOffset;
    int arrayPos = index - frameClass.ptrFields().size();
    if (arrayPos >= 0) {
      return RcOp.SET_OBJ_ARRAY_ELEMENT.block(getObjArray(f), CodeValue.of(arrayPos), value);
    } else {
      return frameClass.setPtr(f, index, value);
    }
  }

  /// Returns a CodeValue equivalent to calling [#takeX(Frame, int)] at runtime.
  CodeValue takeX(CodeValue f, int index) {
    index += ptrOffset;
    int arrayPos = index - frameClass.ptrFields().size();
    if (arrayPos >= 0) {
      return ArrayOps.TAKE_OBJECT.result(getObjArray(f), CodeValue.of(arrayPos));
    } else {
      return frameClass.takeX(f, index);
    }
  }

  /// Contains a FrameAccess for each allocatable element of [FrameClass#CLASSES].
  ///
  /// `WITHOUT_BYTE_ARRAY.get(numInts)` contains the FrameClasses that can store exactly `numInts`
  /// ints, sorted by increasing number of pointer fields; this enables an efficient implementation
  /// of [#select].
  static final ImmutableList<ImmutableList<FrameAccess>> WITHOUT_BYTE_ARRAY;

  /// If there are FrameClasses that can store the required number of ints directly, we will fall
  /// back on using one of these in conjunction with a `byte[]`.
  static final ImmutableList<FrameAccess> WITH_BYTE_ARRAY;

  static {
    ArrayList<ArrayList<FrameAccess>> builder = new ArrayList<>();
    for (FrameClass frameClass : FrameClass.CLASSES) {
      if (frameClass.alloc() == null) {
        continue;
      }
      int nInts = frameClass.longFields().size() * 2 + (frameClass.intField() != null ? 1 : 0);
      int nPtrs = frameClass.ptrFields().size();
      // If D_OFFSET is 0, `extraInt` comes after all the doubles.
      // If D_OFFSET is 4, the unaligned int should be in `i0` if there is one, or otherwise the
      // top half of the last double.
      int extraInt = frameClass.longFields().size() * SizeOf.DOUBLE;
      if (RecordLayout.VarAllocator.D_OFFSET != 0) {
        extraInt = (frameClass.intField() == null) ? extraInt - SizeOf.INT : -4;
      }
      FrameAccess access = new FrameAccess(frameClass, 0, 0, frameClass.byteSize(), extraInt, 0);
      while (builder.size() <= nInts) {
        builder.add(new ArrayList<>());
      }
      ArrayList<FrameAccess> list = builder.get(nInts);
      for (int i = 0; ; i++) {
        if (i == list.size() || nPtrs < list.get(i).frameClass.ptrFields().size()) {
          list.add(i, access);
          break;
        }
      }
    }
    WITHOUT_BYTE_ARRAY =
        builder.stream().map(ImmutableList::copyOf).collect(ImmutableList.toImmutableList());
    // Usually we'll choose a FrameClass with no ints if we're forced to fall back to using a
    // byte[], but for some memory layouts with 8-byte pointers we may have excluded all of
    // those (because they waste space); in that case we'll take one with a single int.
    WITH_BYTE_ARRAY =
        WITHOUT_BYTE_ARRAY.get(0).isEmpty() ? WITHOUT_BYTE_ARRAY.get(1) : WITHOUT_BYTE_ARRAY.get(0);
    // There must be at least one FrameClass in WITH_BYTE_ARRAY that has two or more pointer fields;
    // that ensures our last-resort option of using both a `byte[]` and an `Object[]`.
    assert WITH_BYTE_ARRAY.getLast().frameClass.ptrFields().size() > 1;
  }

  /// Returns a FrameAccess to use for a layout that requires the specified number of ints and
  /// pointers.
  static FrameAccess select(int nInts, int nPtrs, RecordLayout.VarAllocator varAllocator) {
    // First look at FrameClasses that can store at least the requested number of ints.
    FrameAccess best = null;
    for (int i = nInts; i < WITHOUT_BYTE_ARRAY.size(); i++) {
      // Find the one with the smallest size that can hold the requested number of pointers.
      FrameAccess candidate = findBest(WITHOUT_BYTE_ARRAY.get(i), 0, nPtrs, varAllocator);
      // It's possible that the optimal choice has more than the minimal number of ints,
      // so we don't necessarily take the first one we find; instead, save it and look a little
      // further.
      if (best == null) {
        best = candidate;
      } else if (candidate != null) {
        // Once we've got two plausible candidates, pick the better.
        return (candidate.byteSize < best.byteSize) ? candidate : best;
      }
    }
    // If we found just one plausible candidates, take it.
    if (best != null) {
      return best;
    }
    // There were no FrameClasses with enough ints, so switch to using a byte[].
    assert nInts > 0;
    return findBest(WITH_BYTE_ARRAY, varAllocator.numericsByteSize(), nPtrs + 1, varAllocator);
  }

  /// Find the first FrameAccess on the given list that can store the specified number of pointers,
  /// using an Object[] if necessary. Returns null if none of the candidates can be used.
  private static FrameAccess findBest(
      List<FrameAccess> list,
      int byteArraySize,
      int nPtrs,
      RecordLayout.VarAllocator varAllocator) {
    // If none have enough pointers, we will fall back to using the first one that will work with
    // an Object[].
    FrameAccess fallback = null;
    for (FrameAccess access : list) {
      int fcNumPtrs = access.frameClass.ptrFields().size();
      if (fcNumPtrs >= nPtrs) {
        // This will work.
        return access.withParams(byteArraySize, 0, varAllocator);
      } else if (fallback == null && fcNumPtrs >= (byteArraySize == 0 ? 1 : 2)) {
        // To be a fallback candidate we need at least one pointer field for the Object[] and
        // an additional one for the byte[] if byteArraySize is non-zero.
        fallback = access;
      }
    }
    if (fallback == null) {
      return null;
    }
    int objArraySize = nPtrs + 1 - fallback.frameClass.ptrFields().size();
    return fallback.withParams(byteArraySize, objArraySize, varAllocator);
  }
}
