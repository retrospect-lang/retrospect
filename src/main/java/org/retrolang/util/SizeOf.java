/*
 * Copyright 2025 The Retrospect Authors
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

package org.retrolang.util;

import java.util.function.IntPredicate;

/// Static-only class with constants and methods useful for computing the size of various java
/// objects.
public class SizeOf {

  // Statics only
  private SizeOf() {}

  /// The number of bytes required for a pointer.
  public static final int PTR = getProperty("ptr", 4, i -> (i == 4 || i == 8));

  /// The number of bytes required for a boolean.
  public static final int BOOLEAN = 1;

  /// The number of bytes required for a byte.
  public static final int BYTE = 1;

  /// The number of bytes required for a short.
  public static final int SHORT = 2;

  /// The number of bytes required for a int.
  public static final int INT = 4;

  /// The number of bytes required for a long.
  public static final int LONG = 8;

  /// The number of bytes required for a float.
  public static final int FLOAT = 4;

  /// The number of bytes required for a double.
  public static final int DOUBLE = 8;

  // To verify the values for OBJECT_ALIGNMENT, OBJECT_HEADER, and ARRAY_HEADER, download the latest
  // version of jol-cli-*-full.jar from http://central.maven.org/maven2/org/openjdk/jol/jol-cli/
  // and then run e.g.
  // java -Djdk.attach.allowAttachSelf -jar jol-cli-0.9-full.jar \
  //     internals -cp bin 'org.retrolang.impl.Frames$Frame4b4i2d6x'
  // More details: http://openjdk.java.net/projects/code-tools/jol/

  // TODO: write a test that uses that library to verify these values.

  /// The minimum alignment of all objects and arrays; all memory allocations must be multiples of
  /// this.
  public static final int OBJECT_ALIGNMENT =
      getProperty("objAlignment", 8, SizeOf::isValidAlignment);

  /// The number of additional bytes stored with a non-array object.
  public static final int OBJECT_HEADER = getProperty("objHeader", 8, SizeOf::isMultipleOf4);

  /// The number of additional bytes stored with an array object.
  public static final int ARRAY_HEADER = getProperty("arrayHeader", 12, SizeOf::isMultipleOf4);

  /// The number of bytes at the beginning of a `byte[]` before the first double-aligned byte. (This
  /// would have to be a little more complicated if we did not assume that ARRAY_HEADER is a
  /// multiple of 4.)
  public static final int UNALIGNED_ARRAY_BYTES = ARRAY_HEADER % DOUBLE;

  /// Rounds up to the nearest multiple of [#OBJECT_ALIGNMENT].
  public static long roundedAllocSize(long size) {
    return (size + (OBJECT_ALIGNMENT - 1)) & ~(OBJECT_ALIGNMENT - 1);
  }

  /// Returns the number of bytes required for a java object, given the number of bytes required for
  /// its fields.
  ///
  /// Adds [#OBJECT_HEADER] bytes to fieldsSize and then rounds up to the nearest multiple of
  /// [#OBJECT_ALIGNMENT].
  public static long object(long fieldsSize) {
    return roundedAllocSize(OBJECT_HEADER + fieldsSize);
  }

  /// Returns the number of bytes required for a Java array, given the number of elements and the
  /// size of each element.
  ///
  /// The elementSize should not be the size of an object referred to; those objects must be
  /// accounted for separately.
  ///
  /// Adds [#ARRAY_HEADER] bytes to the total data size and then rounds up to the nearest multiple
  /// of [#OBJECT_ALIGNMENT].
  public static long array(long length, long elementSize) {
    // The length and size are taken separately to ensure the multiplication
    // is not done in ints and therefore potentially subject to overflow.
    return roundedAllocSize(ARRAY_HEADER + length * elementSize);
  }

  /// Returns the number of bytes required for a given java array.
  public static long array(Object[] array) {
    return (array == null) ? 0 : SizeOf.array(array.length, PTR);
  }

  /// Returns the number of bytes required for a given java array.
  public static long array(byte[] array) {
    return (array == null) ? 0 : SizeOf.array(array.length, BYTE);
  }

  /// Returns the number of bytes required for a given java array.
  public static long array(boolean[] array) {
    return (array == null) ? 0 : SizeOf.array(array.length, BOOLEAN);
  }

  /// Returns the number of bytes required for a given java array.
  public static long array(int[] array) {
    return (array == null) ? 0 : SizeOf.array(array.length, INT);
  }

  /// Returns the number of bytes required for a given java array.
  public static long array(long[] array) {
    return (array == null) ? 0 : SizeOf.array(array.length, LONG);
  }

  /// Returns the number of bytes required for a given java array.
  public static long array(float[] array) {
    return (array == null) ? 0 : SizeOf.array(array.length, FLOAT);
  }

  /// Returns the number of bytes required for a given java array.
  public static long array(double[] array) {
    return (array == null) ? 0 : SizeOf.array(array.length, DOUBLE);
  }

  /// Returns the number of bytes required to hold a given String.
  public static long string(String string) {
    // This is probably too high for most strings, which use only one byte per character
    // (see JEP 254); on the other hand, it looks like the String objects now have a couple
    // of additional fields (a byte and a boolean), so the object size is a little low.
    // Strings are not expected to be a significant fraction of memory use, so I'm not going
    // to worry about it (and in the future, I plan to stop using Java strings for Retrospect
    // strings anyway).
    return SizeOf.object(SizeOf.PTR + SizeOf.INT) + SizeOf.array(string.length(), 2);
  }

  /// Returns true if the argument is a valid size for a Java object.
  public static boolean isValidSize(long size) {
    return size > 0 && (size & (OBJECT_ALIGNMENT - 1)) == 0;
  }

  /// Returns true if `i` is a positive integer multiple of [#INT].
  private static boolean isMultipleOf4(int i) {
    return (i > 0) && (i & 3) == 0;
  }

  /// Returns true if `i` is a power of 2 divisible by both [#PTR] and [#DOUBLE].
  private static boolean isValidAlignment(int i) {
    return (i > 0) && Integer.bitCount(i) == 1 && (i % PTR) == 0 && (i % DOUBLE) == 0;
  }

  private static int getProperty(String name, int defaultVal, IntPredicate isValid) {
    name = "sizeof." + name;
    String prop = System.getProperty(name);
    if (prop == null) {
      return defaultVal;
    }
    int i;
    try {
      i = Integer.parseInt(prop);
      if (isValid.test(i)) {
        return i;
      }
    } catch (NumberFormatException ignored) {
    }
    throw new IllegalArgumentException(String.format("Bad %s property \"%s\"", name, prop));
  }
}
