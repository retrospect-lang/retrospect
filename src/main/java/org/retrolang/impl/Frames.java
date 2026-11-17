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

package org.retrolang.impl;

import com.google.common.collect.ImmutableList;

/// A statics-only class that defines all the available subclasses of Frame. Each subclass defines a
/// different combination of numeric and pointer fields as reflected in its name, e.g. Frame3i2x has
/// has room to store three ints (or one int and one double) and two pointers.
///
/// The particular configurations defined here were somewhat arbitrarily chosen; when Retrospect is
/// in production it might be worth gathering data to enable a more informed choice.
public class Frames {
  static final ImmutableList<Class<? extends Frame>> CLASSES =
      ImmutableList.of(
          Frame1i1x.class,
          Frame2i1x.class,
          Frame3i1x.class,
          Frame0i2x.class,
          Frame1i2x.class,
          Frame2i2x.class,
          Frame3i2x.class,
          Frame0i3x.class,
          Frame1i3x.class,
          Frame2i3x.class,
          Frame3i3x.class);

  public static class Frame1i1x extends Frame {
    int i0;
    Object x0;

    @Override
    int frameClassIndex() {
      return 0;
    }
  }

  public static class Frame2i1x extends Frame {
    long j0;
    Object x0;

    @Override
    int frameClassIndex() {
      return 1;
    }
  }

  public static class Frame3i1x extends Frame {
    int i0;
    long j0;
    Object x0;

    @Override
    int frameClassIndex() {
      return 2;
    }
  }

  public static class Frame0i2x extends Frame {
    Object x0, x1;

    @Override
    int frameClassIndex() {
      return 3;
    }
  }

  public static class Frame1i2x extends Frame1i1x {
    Object x1;

    @Override
    int frameClassIndex() {
      return 4;
    }
  }

  public static class Frame2i2x extends Frame2i1x {
    Object x1;

    @Override
    int frameClassIndex() {
      return 5;
    }
  }

  public static class Frame3i2x extends Frame3i1x {
    Object x1;

    @Override
    int frameClassIndex() {
      return 6;
    }
  }

  public static class Frame0i3x extends Frame0i2x {
    Object x2;

    @Override
    int frameClassIndex() {
      return 7;
    }
  }

  public static class Frame1i3x extends Frame1i2x {
    Object x2;

    @Override
    int frameClassIndex() {
      return 8;
    }
  }

  public static class Frame2i3x extends Frame2i2x {
    Object x2;

    @Override
    int frameClassIndex() {
      return 9;
    }
  }

  public static class Frame3i3x extends Frame3i2x {
    Object x2;

    @Override
    int frameClassIndex() {
      return 10;
    }
  }

  private Frames() {}
}
