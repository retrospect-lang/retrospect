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

import com.google.common.base.Preconditions;
import com.google.common.collect.ImmutableList;
import com.google.common.flogger.FluentLogger;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandleProxies;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.regex.Pattern;
import org.retrolang.code.Block;
import org.retrolang.code.CodeBuilder;
import org.retrolang.code.CodeValue;
import org.retrolang.code.FutureBlock;
import org.retrolang.code.Op;
import org.retrolang.code.Register;
import org.retrolang.code.ReturnBlock;
import org.retrolang.code.SetBlock;
import org.retrolang.code.TestBlock;
import org.retrolang.code.ThrowBlock;
import org.retrolang.code.ValueInfo;
import org.retrolang.util.Bits;
import org.retrolang.util.SizeOf;

/// A FrameClass instance is created for each subclass of Frame listed in [Frames#CLASSES].
///
/// Not all FrameClasses will be used; depending on [SizeOf#PTR] and [SizeOf#OBJECT_ALIGNMENT], some
/// subclasses will be skipped because they leave unused space after each instance. For example, for
/// OpenJDK 27 (8-byte object headers, 4-byte pointers, 8-byte alignment) an instance of Frame2i1x
/// would use just as much space (32 bytes) as an instance of Frame3i1x or Frame2i2x, but each of
/// the latter alternatives provides an additional field. The static initializer in this class does
/// the computation for each frame subclass, and identifies those that make the most efficient use
/// of memory.
///
/// (Note that preferring a Frame2i2x over a Frame2i1x when storing 2 ints and 1 pointer doesn't
/// save any memory (since the extra field is unused), but reducing the total number of frame
/// classes used simplifies some of the code we generate and may make Java's memory management more
/// efficient.)
///
/// [#index] is this index of [#javaClass] in [Frames#CLASSES]; it should also be the value returned
/// by [Frame#frameClassIndex] on any instance.
///
/// [#alloc] is an Op (of type `Frame <- (Allocator)``) that constructs a new instance of this
/// subclass, or null if this FrameClass is not used.
///
/// [#duplicate] is an Op (of type `Frame <- (Frame, Allocator)``) that copies an instance of this
/// subclass into a newly-constructed instance (pointer values are copied using
/// [Allocator#duplicate]), or null if this FrameClass is not used.
///
/// [#testInstanceOf] is an Op (of type `int <- (Object)``) that returns 1 if the argument is a
/// instance of this subclass. Even if this FrameClass is not used, subclasses of it may be used, so
/// this field is never null.
///
/// [#byteSize] is the amount of memory consumed by each instance of this subclass, including object
/// overhead and padding.
///
/// [#intField] contains the accessors for the `i0` field, or null if this subclass does not have an
/// `i0` field.
///
/// [#longFields] contains the accessors for the `j0`, `j1`, etc. fields.
///
/// [#ptrFields] contains the accessors for the `x0`, `x1`, etc. fields.
///
/// If this subclass inherits from another Frame subclass, [#parent] is the corresponding
/// FrameClass; otherwise it is null.
public record FrameClass(
    Class<? extends Frame> javaClass,
    String name,
    int index,
    Op alloc,
    Op duplicate,
    Op testInstanceOf,
    int byteSize,
    NumericField intField,
    ImmutableList<NumericField> longFields,
    ImmutableList<PointerField> ptrFields,
    FrameClass parent) {

  private static final FluentLogger logger = FluentLogger.forEnclosingClass();

  interface FrameField {
    Op get();
  }

  /// A (getter, setter) pair for an int or long field.
  record NumericField(Op get, Op set) implements FrameField {
    static NumericField forField(Field f) {
      Op get = Op.getField(f.getDeclaringClass(), f.getName(), f.getType());
      return new NumericField(get, get.setter().build());
    }
  }

  /// Ops for getting and setting a pointer field. In addition to the basic getter and setter, there
  /// is a getter that handles frame replacement (`getValue`), a getter that also sets the field to
  /// null (`take`), a setter that returns the object after changing it (`setAndReturn`), and a
  /// CompareAndSet instance (only used when the field's value has undergone frame replacement).
  record PointerField(Op get, Op getValue, Op set, Op setAndReturn, Op take, CompareAndSet cas)
      implements FrameField {
    static PointerField forField(Field f) {
      Class<?> javaClass = f.getDeclaringClass();
      Op get = Op.getField(javaClass, f.getName(), Object.class);
      Op set = new RcOp.RcOpBuilder(get.setter().build()).argIsRcIn(1).build();
      Op setAndReturn = set.returningArg(0);
      Op take = new RcOp.RcOpBuilder(get.taker().build()).resultIsRcOut().build();
      // For `getValue`, we need a CompareAndSet for this field.
      VarHandle varHandle = Handle.forVar(f);
      CompareAndSet cas =
          MethodHandleProxies.asInterfaceInstance(
              CompareAndSet.class, varHandle.toMethodHandle(VarHandle.AccessMode.COMPARE_AND_SET));
      // A MethodHandle Object <- (Object, Frame) that checks whether its first arg is a
      // replaced frame, and if so returns the replacement and updates this pointer field in the
      // second arg
      MethodHandle mh = MethodHandles.insertArguments(CHECK_FOR_REPLACEMENT, 2, cas);
      // The same MethodHandle, but with type Object <- (Object, javaClass)
      mh = mh.asType(mh.type().changeParameterType(1, javaClass));
      // A MethodHandle Object <- (javaClass) that retrieves the pointer field of its arg, checks
      // if it is a replaced frame, and if so returns the replacement and updates the field
      MethodHandle getValueMH =
          MethodHandles.foldArguments(mh, varHandle.toMethodHandle(VarHandle.AccessMode.GET));
      Op getValue = Op.forMethodHandle(get.name + ".getValue", getValueMH).build();
      return new PointerField(get, getValue, set, setAndReturn, take, cas);
    }
  }

  /// The expected name of each field in a FrameClass subtype.
  private static final Pattern FIELD_NAME = Pattern.compile("[ijx]\\d+");

  /// Ignore weird fields added by coverage analysis.
  private static final Pattern IGNORED_FIELD_NAME = Pattern.compile("__.*__");

  /// A FrameClass instance corresponding to each element of [Frames#CLASSES].
  static final ImmutableList<FrameClass> CLASSES;

  /// Contains the indices of all FrameClass subtypes that are either allocated directly or are a
  /// superclass of a class that is allocated directly.
  private static final Bits used;

  /// A MethodHandle that implements [#alloc(Allocator, int)]. Not used for code generation.
  private static final MethodHandle mhAlloc;

  /// A MethodHandle that implements [#duplicate(Frame, TState)]. Not used for code generation.
  private static final MethodHandle mhDuplicate;

  /// A MethodHandle that implements [#getInt(Frame)]. Not used for code generation.
  private static final MethodHandle mhGetInt;

  /// A MethodHandle that implements [#setInt(Frame, int)]. Not used for code generation.
  private static final MethodHandle mhSetInt;

  /// A MethodHandle that implements [#getLong(Frame, int)]. Not used for code generation.
  private static final MethodHandle mhGetLong;

  /// A MethodHandle that implements [#setLong(Frame, int, long)]. Not used for code generation.
  private static final MethodHandle mhSetLong;

  /// A MethodHandle that implements [#getPtr(Frame, int)]. Not used for code generation.
  private static final MethodHandle mhGetPtr;

  /// A MethodHandle that implements [#setPtr(Frame, int, Object)]. Not used for code generation.
  private static final MethodHandle mhSetPtr;

  /// A MethodHandle that implements [#visitRefs]. Not used for code generation.
  private static final MethodHandle mhVisitRefs;

  /// An Op of type `IllegalArgumentException <- ()` that constructs a new IllegalArgumentException.
  private static final Op NEW_ILLEGAL_ARG_EXCEPTION =
      Op.forMethodHandle(
              "new IllegalArgumentException", Handle.forConstructor(IllegalArgumentException.class))
          .build();

  /// An Op of type `Class <- (Object)` that calls [Object#getClass].
  private static final Op GET_CLASS = Op.forMethod(Object.class, "getClass").build();

  /// An Op of type `void <- (RefVisitor, Object)` that calls [RefVisitor#visit].
  private static final Op VISIT_OBJ = Op.forMethod(RefVisitor.class, "visit", Object.class).build();

  /// An Op of type `void <- (Allocator, RefCounted, long)` that calls [Allocator#recordAlloc].
  private static final Op RECORD_ALLOC =
      Op.forMethod(Allocator.class, "recordAlloc", RefCounted.class, long.class)
          .hasSideEffect()
          .build();

  /// A MethodHandle of type `Object <- (Object, Frame, CompareAndSet)` that calls
  /// [#checkForReplacement].
  private static final MethodHandle CHECK_FOR_REPLACEMENT =
      Handle.forMethod(
          FrameClass.class, "checkForReplacement", Object.class, Frame.class, CompareAndSet.class);

  static {
    FrameClass[] classes = new FrameClass[Frames.CLASSES.size()];
    int maxLong = -1;
    int maxPtr = -1;
    Bits.Builder usedBuilder = new Bits.Builder();
    boolean keepAllOneInt;
    {
      // Frame subclasses with `i0` as their only numeric field are particularly useful for
      // varrays, but if e.g. OBJECT_ALIGNMENT and SizeOf.PTR are both 8 and
      // OBJECT_HEADER + Frame.BASE_SIZE + SizeOf.INT is not divisible by 8, the "don't use
      // subclasses that leave unused space" heuristic would end up excluding all of them.
      // If that happens we're better off including all of them.
      assert SizeOf.OBJECT_ALIGNMENT % SizeOf.PTR == 0;
      long i = (SizeOf.OBJECT_HEADER + Frame.BASE_SIZE + SizeOf.INT) % SizeOf.OBJECT_ALIGNMENT;
      keepAllOneInt = (i % SizeOf.PTR) != 0;
    }
    for (int i = 0; i < classes.length; i++) {
      Class<? extends Frame> javaClass = Frames.CLASSES.get(i);

      // Sanity check the frameClassIndex() definition
      Frame instance;
      try {
        instance = javaClass.getConstructor().newInstance();
      } catch (ReflectiveOperationException e) {
        throw new AssertionError(e);
      }
      int fci = instance.frameClassIndex();
      Preconditions.checkState(
          fci == i, "%s.frameClassIndex() expected %s, returned %s", javaClass, i, fci);

      // Collect the declared fields, add them to any inherited from the superclass, and make sure
      // that all our assumptions hold.
      NumericField intField = null;
      List<NumericField> longFields = new ArrayList<>();
      List<PointerField> ptrFields = new ArrayList<>();
      FrameClass parent = null;
      if (javaClass.getSuperclass() != Frame.class) {
        int parentIndex = Frames.CLASSES.indexOf(javaClass.getSuperclass());
        parent = classes[parentIndex];
        intField = parent.intField;
        longFields.addAll(parent.longFields);
        ptrFields.addAll(parent.ptrFields);
      }
      // All of the fields should be named "i0" or "j42" or "x42" (for some value of 42).
      // This is made a little complicated because the results of
      // getDeclaredFields() are not necessarily in any helpful order.
      for (Field field : javaClass.getDeclaredFields()) {
        String name = field.getName();
        if (IGNORED_FIELD_NAME.matcher(name).matches()) {
          continue;
        }
        Preconditions.checkArgument(FIELD_NAME.matcher(name).matches());
        int index = Integer.parseInt(name.substring(1));
        switch (name.charAt(0)) {
          case 'i' -> {
            Preconditions.checkArgument(
                field.getType() == int.class && index == 0 && intField == null);
            intField = NumericField.forField(field);
          }
          case 'j' -> {
            Preconditions.checkArgument(field.getType() == long.class);
            add(longFields, index, NumericField.forField(field));
            maxLong = Math.max(maxLong, index);
          }
          case 'x' -> {
            Preconditions.checkArgument(field.getType() == Object.class);
            add(ptrFields, index, PointerField.forField(field));
            maxPtr = Math.max(maxPtr, index);
          }
        }
      }
      // Make sure that the "j" and "x" fields are numbered contiguously.
      Preconditions.checkArgument(!longFields.contains(null));
      Preconditions.checkArgument(!ptrFields.contains(null));

      String name = Handle.simpleName(javaClass);

      long totalFieldsSize =
          Frame.BASE_SIZE
              + ptrFields.size() * (long) SizeOf.PTR
              + longFields.size() * (long) SizeOf.LONG
              + (intField == null ? 0 : SizeOf.INT);
      int byteSize = Math.toIntExact(SizeOf.object(totalFieldsSize));

      Op alloc;
      Op duplicate;
      // If adding one byte of additional fields would increase the size of the object, there's no
      // wasted padding and we'll use this class.
      if (byteSize < SizeOf.object(totalFieldsSize + 1)
          || (keepAllOneInt && intField != null && longFields.isEmpty())) {
        // Set `used` for this FrameClass and all its parents.
        usedBuilder.set(i);
        for (FrameClass p = parent; p != null && usedBuilder.set(p.index); p = p.parent) {}

        {
          // Build a MethodHandle with type Frame <- (Allocator)
          CodeBuilder cb = new CodeBuilder();
          Register allocator = cb.newArg(Allocator.class);
          Register result = cb.newRegister(Frame.class);
          MethodHandle constructor = Handle.forConstructor(javaClass);
          String opName = "new" + name;
          Op constructorOp = Op.forMethodHandle(opName, constructor).hasSideEffect().build();
          new SetBlock(result, constructorOp.result()).addTo(cb);
          RECORD_ALLOC.block(allocator, result, CodeValue.of(byteSize)).addTo(cb);
          new ReturnBlock(result).addTo(cb);
          MethodHandle mh = cb.load(opName, "FrameClass", Frame.class, Handle.lookup);
          alloc = RcOp.forMethodHandle(opName, mh).resultIsRcOut().hasSideEffect().build();
        }
        {
          // Build a MethodHandle with type Frame <- (Frame, Allocator)
          CodeBuilder cb = new CodeBuilder();
          Register src = cb.newArg(Frame.class);
          Register allocator = cb.newArg(Allocator.class);
          Register result = cb.newRegister(Frame.class);
          new SetBlock(result, alloc.result(allocator)).addTo(cb);
          longFields.forEach(field -> field.set.block(result, field.get.result(src)).addTo(cb));
          if (intField != null) {
            intField.set.block(result, intField.get.result(src)).addTo(cb);
          }
          ptrFields.forEach(field ->
              field
                  .set
                  .block(result, TState.DUPLICATE_OP.result(field.get.result(src), allocator))
                  .addTo(cb));
          new ReturnBlock(result).addTo(cb);
          String opName = "dup" + name;
          MethodHandle mh = cb.load(opName, "FrameClass", Frame.class, Handle.lookup);
          duplicate = RcOp.forMethodHandle(opName, mh).resultIsRcOut().hasSideEffect().build();
        }
      } else {
        // We won't use this class, but we still create the corresponding FrameClass since it
        // might have subclasses that we decide to use.
        alloc = null;
        duplicate = null;
      }
      classes[i] =
          new FrameClass(
              javaClass,
              name,
              i,
              alloc,
              duplicate,
              Op.instanceOf(javaClass),
              byteSize,
              intField,
              ImmutableList.copyOf(longFields),
              ImmutableList.copyOf(ptrFields),
              parent);
    }
    CLASSES = ImmutableList.copyOf(classes);
    List<String> willNotAllocate =
        CLASSES.stream().filter(c -> c.alloc == null).map(FrameClass::name).toList();
    if (willNotAllocate.isEmpty()) {
      logger.atInfo().log("Using all Frame subclasses");
    } else {
      logger.atInfo().log(
          "Will not use %s Frame subclasses: %s", willNotAllocate.size(), willNotAllocate);
    }
    used = usedBuilder.build();
    // Now that we know all the classes that we will use, build the generic MethodHandles that
    // explicitly dispatch on frame class (or in the case of alloc, on the frameClassIndex
    // argument).
    // These are used only when running non-generated code (generated code can use a class-specific
    // Op).
    {
      /// Build [#mhAlloc].
      CodeBuilder cb = new CodeBuilder();
      Register allocator = cb.newArg(Allocator.class);
      Register frameClassIndex = cb.newArg(int.class);
      for (FrameClass frameClass : CLASSES) {
        if (frameClass.alloc != null) {
          FutureBlock next = new FutureBlock();
          new TestBlock.IsEq(
                  CodeBuilder.OpCodeType.INT, frameClassIndex, CodeValue.of(frameClass.index))
              .setBranch(false, next)
              .addTo(cb);
          new ReturnBlock(frameClass.alloc.result(allocator)).addTo(cb);
          cb.setNext(next);
        }
      }
      new ThrowBlock(NEW_ILLEGAL_ARG_EXCEPTION.result()).addTo(cb);
      mhAlloc = cb.load("alloc", "FrameClass", Frame.class, Handle.lookup);
    }
    {
      /// Build [#mhDuplicate].
      CodeBuilder cb = new CodeBuilder();
      Register frame = cb.newArg(Frame.class);
      Register tstate = cb.newArg(TState.class);
      Register result = cb.newRegister(Frame.class);
      forEachClass(
          cb,
          frame,
          frameClass -> new SetBlock(result, frameClass.duplicate.result(frame, tstate)).addTo(cb),
          null);
      new ReturnBlock(result).addTo(cb);
      mhDuplicate = cb.load("duplicate", "FrameClass", Frame.class, Handle.lookup);
    }
    {
      /// Build [#mhGetInt].
      CodeBuilder cb = new CodeBuilder();
      Register frame = cb.newArg(Frame.class);
      forEachClassWithField(
          cb,
          frame,
          frameClass -> frameClass.intField,
          intField -> new ReturnBlock(intField.get.result(frame)).addTo(cb));
      mhGetInt = cb.load("getI0", "FrameClass", int.class, Handle.lookup);
    }
    {
      /// Build [#mhSetInt].
      CodeBuilder cb = new CodeBuilder();
      Register frame = cb.newArg(Frame.class);
      Register value = cb.newArg(int.class);
      FutureBlock done = new FutureBlock();
      forEachClassWithField(
          cb,
          frame,
          frameClass -> frameClass.intField,
          intField -> {
            intField.set.block(frame, value).addTo(cb);
            cb.branchTo(done);
          });
      cb.setNext(done);
      new ReturnBlock(null).addTo(cb);
      mhSetInt = cb.load("setI0", "FrameClass", void.class, Handle.lookup);
    }
    {
      /// Build [#mhGetLong].
      CodeBuilder cb = new CodeBuilder();
      Register frame = cb.newArg(Frame.class);
      Register index = cb.newArg(int.class);
      for (int i = 0; i <= maxLong; i++) {
        FutureBlock next = new FutureBlock();
        new TestBlock.IsEq(CodeBuilder.OpCodeType.INT, index, CodeValue.of(i))
            .setBranch(false, next)
            .addTo(cb);
        int finalI = i;
        forEachClassWithField(
            cb,
            frame,
            frameClass -> getIfPresent(frameClass.longFields, finalI),
            longField -> new ReturnBlock(longField.get.result(frame)).addTo(cb));
        cb.setNext(next);
      }
      new ThrowBlock(NEW_ILLEGAL_ARG_EXCEPTION.result()).addTo(cb);
      mhGetLong = cb.load("getJ", "FrameClass", long.class, Handle.lookup);
    }
    {
      /// Build [#mhSetLong].
      CodeBuilder cb = new CodeBuilder();
      Register frame = cb.newArg(Frame.class);
      Register index = cb.newArg(int.class);
      Register value = cb.newArg(long.class);
      FutureBlock done = new FutureBlock();
      for (int i = 0; i <= maxLong; i++) {
        FutureBlock next = new FutureBlock();
        new TestBlock.IsEq(CodeBuilder.OpCodeType.INT, index, CodeValue.of(i))
            .setBranch(false, next)
            .addTo(cb);
        int finalI = i;
        forEachClassWithField(
            cb,
            frame,
            frameClass -> getIfPresent(frameClass.longFields, finalI),
            longField -> {
              longField.set.block(frame, value).addTo(cb);
              cb.branchTo(done);
            });
        cb.setNext(next);
      }
      new ThrowBlock(NEW_ILLEGAL_ARG_EXCEPTION.result()).addTo(cb);
      cb.setNext(done);
      new ReturnBlock(null).addTo(cb);
      mhSetLong = cb.load("setJ", "FrameClass", void.class, Handle.lookup);
    }
    {
      /// Build [#mhGetPtr].
      CodeBuilder cb = new CodeBuilder();
      Register frame = cb.newArg(Frame.class);
      Register index = cb.newArg(int.class);
      for (int i = 0; i <= maxPtr; i++) {
        FutureBlock next = new FutureBlock();
        new TestBlock.IsEq(CodeBuilder.OpCodeType.INT, index, CodeValue.of(i))
            .setBranch(false, next)
            .addTo(cb);
        int finalI = i;
        forEachClassWithField(
            cb,
            frame,
            frameClass -> getIfPresent(frameClass.ptrFields, finalI),
            ptrField -> new ReturnBlock(ptrField.get.result(frame)).addTo(cb));
        cb.setNext(next);
      }
      new ThrowBlock(NEW_ILLEGAL_ARG_EXCEPTION.result()).addTo(cb);
      mhGetPtr = cb.load("getX", "FrameClass", Object.class, Handle.lookup);
    }
    {
      /// Build [#mhSetPtr].
      CodeBuilder cb = new CodeBuilder();
      Register frame = cb.newArg(Frame.class);
      Register index = cb.newArg(int.class);
      Register value = cb.newArg(Object.class);
      FutureBlock done = new FutureBlock();
      for (int i = 0; i <= maxPtr; i++) {
        FutureBlock next = new FutureBlock();
        new TestBlock.IsEq(CodeBuilder.OpCodeType.INT, index, CodeValue.of(i))
            .setBranch(false, next)
            .addTo(cb);
        int finalI = i;
        forEachClassWithField(
            cb,
            frame,
            frameClass -> getIfPresent(frameClass.ptrFields, finalI),
            ptrField -> {
              ptrField.set.block(frame, value).addTo(cb);
              cb.branchTo(done);
            });
        cb.setNext(next);
      }
      new ThrowBlock(NEW_ILLEGAL_ARG_EXCEPTION.result()).addTo(cb);
      cb.setNext(done);
      new ReturnBlock(null).addTo(cb);
      mhSetPtr = cb.load("setX", "FrameClass", void.class, Handle.lookup);
    }
    {
      /// Build [#mhVisitRefs].
      CodeBuilder cb = new CodeBuilder();
      Register frame = cb.newArg(Frame.class);
      Register visitor = cb.newArg(RefVisitor.class);
      Register isReleaser = cb.newRegister(int.class);
      Register result = cb.newRegister(int.class);
      Register ptr = cb.newRegister(Object.class);
      new SetBlock(isReleaser, TState.IS_RELEASER_OP.result(visitor)).addTo(cb);
      forEachClass(
          cb,
          frame,
          frameClass -> new SetBlock(result, CodeValue.of(frameClass.byteSize)).addTo(cb),
          frameClass -> {
            forEachPtrField(
                frameClass,
                field -> {
                  FutureBlock next = new FutureBlock();
                  new SetBlock(ptr, field.get.result(frame)).addTo(cb);
                  new TestBlock.IsEq(CodeBuilder.OpCodeType.OBJ, ptr, CodeValue.NULL)
                      .setBranch(true, next)
                      .addTo(cb);
                  FutureBlock notReleaser = new FutureBlock();
                  new TestBlock.IsNonZero(isReleaser).setBranch(false, notReleaser).addTo(cb);
                  field.set.block(frame, CodeValue.NULL).addTo(cb);
                  cb.mergeNext(notReleaser);
                  VISIT_OBJ.block(visitor, ptr).addTo(cb);
                  cb.mergeNext(next);
                });
          });
      new ReturnBlock(result).addTo(cb);
      mhVisitRefs = cb.load("visitRefs", "FrameClass", long.class, Handle.lookup);
    }
  }

  /// Sets the specified element of `list` (which must be null) to `element`. If `list`'s size is
  /// less than or equal to `index`, first pads it with nulls.
  private static <T> void add(List<T> list, int index, T element) {
    if (list.size() > index) {
      Preconditions.checkState(list.set(index, element) == null);
    } else {
      list.addAll(list.size(), Collections.nCopies(index - list.size(), null));
      list.add(element);
    }
  }

  /// Returns the specified list element, or null if `index` is too large.
  private static <T> T getIfPresent(List<T> list, int index) {
    return (list.size() > index) ? list.get(index) : null;
  }

  /// Returns the class that declared the given field.
  private static Class<?> declaringClass(FrameField field) {
    return field.get().argTypes.get(0);
  }

  /// Emits instructions to do something with some field of `r`. For each FrameClass that contains
  /// the field (as returned by `getField`), tests if `r` has that FrameClass and if so executes the
  /// instructions emitted by `emitter`.
  ///
  /// For example, if `getField` is `f -> f.intField` this will assume that `r` is one of the types
  /// that contains an `i0` field, and emit code to handle them all.
  private static <T extends FrameField> void forEachClassWithField(
      CodeBuilder cb, Register r, Function<FrameClass, T> getField, Consumer<T> emitter) {
    // We can assume that `r` is one of the types for which `getField` returns a non-null value,
    // so we skip emitting a type check for the last of the possible types.
    T savedField = null;
    FrameClass savedFrameClass = null;
    for (FrameClass frameClass : CLASSES) {
      if (!used.test(frameClass.index)) {
        continue;
      }
      T field = getField.apply(frameClass);
      if (field != null && declaringClass(field) == frameClass.javaClass) {
        // If we have more than one field we start emitting type checks.
        if (savedField != null) {
          FutureBlock next = new FutureBlock();
          new TestBlock.IsNonZero(savedFrameClass.testInstanceOf.result(r))
              .setBranch(false, next)
              .addTo(cb);
          emitter.accept(savedField);
          cb.setNext(next);
        }
        savedField = field;
        savedFrameClass = frameClass;
      }
    }
    assert savedField != null;
    emitter.accept(savedField);
  }

  /// Emits instructions to do something based on `r`'s class and superclasses. Executes the code
  /// emitted by `handleDirect` with `r`'s class, and (if `handleIndirect` is non-null) the code
  /// emitted by `handleIndirect` with each of `r`s superclasses.
  private static void forEachClass(
      CodeBuilder cb,
      Register frame,
      Consumer<FrameClass> handleDirect,
      Consumer<FrameClass> handleIndirect) {
    Register argClass = cb.newRegister(Class.class);
    new SetBlock(argClass, GET_CLASS.result(frame)).addTo(cb);
    FutureBlock done = new FutureBlock();
    FutureBlock[] handlers;
    // If there is a handleIndirect emitter, create a FutureBlock corresponding to each (used)
    // FrameClass where we will emit the code for that class.
    if (handleIndirect == null) {
      handlers = null;
    } else {
      handlers = new FutureBlock[CLASSES.size()];
      Arrays.setAll(handlers, i -> used.test(i) ? new FutureBlock() : null);
    }
    for (FrameClass frameClass : CLASSES) {
      if (frameClass.alloc == null) {
        continue;
      }
      FutureBlock next = new FutureBlock();
      new TestBlock.IsEq(CodeBuilder.OpCodeType.OBJ, argClass, CodeValue.of(frameClass.javaClass))
          .setBranch(false, next)
          .addTo(cb);
      handleDirect.accept(frameClass);
      cb.branchTo((handleIndirect == null) ? done : handlers[frameClass.index]);
      cb.setNext(next);
    }
    new ThrowBlock(NEW_ILLEGAL_ARG_EXCEPTION.result()).addTo(cb);
    if (handleIndirect != null) {
      for (int i = handlers.length - 1; i >= 0; i--) {
        if (handlers[i] == null) {
          continue;
        }
        cb.setNext(handlers[i]);
        handleIndirect.accept(CLASSES.get(i));
        FrameClass frameClass = CLASSES.get(i);
        cb.branchTo((frameClass.parent != null) ? handlers[frameClass.parent.index] : done);
      }
    }
    cb.setNext(done);
  }

  /// Emits instructions to do something with each pointer field declared by `frameClass`.
  private static void forEachPtrField(FrameClass frameClass, Consumer<PointerField> emitter) {
    for (int j = frameClass.ptrFields.size() - 1; j >= 0; j--) {
      PointerField field = frameClass.ptrFields.get(j);
      if (declaringClass(field) != frameClass.javaClass) {
        break;
      }
      emitter.accept(field);
    }
  }

  /// Returns the FrameClass corresponding to the given Frame's type.
  static FrameClass fromInstance(Frame f) {
    FrameClass result = CLASSES.get(f.frameClassIndex());
    assert result.alloc != null;
    return result;
  }

  /// Returns a new instance of the FrameClass with the given index.
  @RC.Out
  static Frame alloc(Allocator allocator, int frameClassIndex) {
    try {
      return (Frame) mhAlloc.invokeExact(allocator, frameClassIndex);
    } catch (RuntimeException | Error e) {
      throw e;
    } catch (Throwable e) {
      throw new AssertionError(e);
    }
  }

  /// Duplicates any instance of a class in [Frames#CLASSES]. Pointer fields are copied by calling
  /// [Allocator#duplicate].
  @RC.Out
  static Frame duplicate(Frame f, TState tstate) {
    try {
      return (Frame) mhDuplicate.invokeExact(f, tstate);
    } catch (RuntimeException | Error e) {
      throw e;
    } catch (Throwable e) {
      throw new AssertionError(e);
    }
  }

  /// Returns the value of the `i0` field for any instance of a class in [Frames#CLASSES] that has
  /// one.
  static int getInt(Frame f) {
    try {
      return (int) mhGetInt.invokeExact(f);
    } catch (RuntimeException | Error e) {
      throw e;
    } catch (Throwable e) {
      throw new AssertionError(e);
    }
  }

  /// Sets the value of the `i0` field for any instance of a class in [Frames#CLASSES] that has one.
  static void setInt(Frame f, int v) {
    try {
      mhSetInt.invokeExact(f, v);
    } catch (RuntimeException | Error e) {
      throw e;
    } catch (Throwable e) {
      throw new AssertionError(e);
    }
  }

  /// Returns the value of the specified `j` field for any instance of a class in [Frames#CLASSES]
  /// that has one.
  static long getLong(Frame f, int index) {
    try {
      return (long) mhGetLong.invokeExact(f, index);
    } catch (RuntimeException | Error e) {
      throw e;
    } catch (Throwable e) {
      throw new AssertionError(e);
    }
  }

  /// Sets the value of the specified `j` field for any instance of a class in [Frames#CLASSES] that
  /// has one.
  static void setLong(Frame f, int index, long v) {
    try {
      mhSetLong.invokeExact(f, index, v);
    } catch (RuntimeException | Error e) {
      throw e;
    } catch (Throwable e) {
      throw new AssertionError(e);
    }
  }

  /// Returns the value of the specified `x` field for any instance of a class in [Frames#CLASSES]
  /// that has one.
  static Object getPtr(Frame f, int index) {
    try {
      return mhGetPtr.invokeExact(f, index);
    } catch (RuntimeException | Error e) {
      throw e;
    } catch (Throwable e) {
      throw new AssertionError(e);
    }
  }

  /// Returns the same value as [#getPtr(Frame, int)], but cast to a Value. If the stored value is a
  /// replaced frame it will be updated to the new version.
  Value getValue(Frame f, int index) {
    return (Value) checkForReplacement(getPtr(f, index), f, ptrFields.get(index).cas);
  }

  /// Sets the value of the specified `x` field for any instance of a class in [Frames#CLASSES] that
  /// has one.
  static void setPtr(Frame f, int index, @RC.In Object v) {
    try {
      mhSetPtr.invokeExact(f, index, v);
    } catch (RuntimeException | Error e) {
      throw e;
    } catch (Throwable e) {
      throw new AssertionError(e);
    }
  }

  /// Implements [RefCounted#visitRefs] for any instance of a class in [Frames#CLASSES].
  static long visitRefs(Frame f, RefVisitor visitor) {
    try {
      return (long) mhVisitRefs.invokeExact(f, visitor);
    } catch (RuntimeException | Error e) {
      throw e;
    } catch (Throwable e) {
      throw new AssertionError(e);
    }
  }

  /// Returns a CodeValue equivalent to calling [#getInt(Frame)] at runtime.
  CodeValue getInt(CodeValue f) {
    return getInt(f, null);
  }

  /// Returns a CodeValue equivalent to calling [#getInt(Frame)] at runtime; if `infoOverride` is
  /// non-null, it will be assumed to be true of the returned value.
  CodeValue getInt(CodeValue f, ValueInfo infoOverride) {
    return intField.get().resultWithInfo(infoOverride, f);
  }

  /// Returns a CodeValue equivalent to calling [#setInt(Frame, int)] at runtime.
  Block setInt(CodeValue f, CodeValue value) {
    return intField.set().block(f, value);
  }

  /// Returns a CodeValue equivalent to calling [#getLong(Frame, int)] at runtime.
  CodeValue getLong(CodeValue f, int index) {
    return longFields.get(index).get.result(f);
  }

  /// Returns a Block equivalent to calling [#setLong(Frame, int, long)] at runtime.
  Block setLong(CodeValue f, int index, CodeValue value) {
    return longFields.get(index).set.block(f, value);
  }

  /// Returns a CodeValue equivalent to calling [#getPtr(Frame, int)] at runtime.
  CodeValue getPtr(CodeValue f, int index) {
    return ptrFields.get(index).get.result(f);
  }

  /// Returns a CodeValue equivalent to calling [#getValue(Frame, int)] at runtime.
  CodeValue getValue(CodeValue f, int index) {
    return ptrFields.get(index).getValue.result(f);
  }

  /// Returns a CodeValue equivalent to calling [#setPtr(Frame, int, Object)] at runtime.
  Block setPtr(CodeValue f, int index, CodeValue value) {
    return ptrFields.get(index).set.block(f, value);
  }

  /// Returns a CodeValue that evaluates to the same result as [#getPtr(CodeValue, int)] but also
  /// sets the field to null.
  CodeValue takeX(CodeValue f, int index) {
    return ptrFields.get(index).take.result(f);
  }

  /// A wrapper interface for [VarHandle#compareAndSet] on one of Frame's pointer fields.
  public interface CompareAndSet {
    boolean compareAndSet(Frame frame, Object expectedValue, Object newValue);
  }

  /// If `v` (a value we've just read from a pointer field in `f`) is a Frame that has evolved,
  /// returns its replacement and tries to update the field in `f` using `cas`; otherwise just
  /// returns `v`.
  static Object checkForReplacement(Object v, Frame f, CompareAndSet cas) {
    if (v instanceof Frame vf) {
      Frame.Replacement replacement = Frame.getReplacement(vf);
      if (replacement != null) {
        Frame result = replacement.newFrame;
        if (replacement.isComplete()) {
          // This frame's replacement is visible to everyone, so we can update
          // the source to point to the replacement.
          TState tstate = TState.get();
          if (tstate == null || tstate.tracker() == null) {
            // This thread isn't bound to a ResourceTracker (probably it's just trying to toString()
            // a Value it encountered somewhere), so it's not allowed to modify anything.
            return result;
          }
          if (cas.compareAndSet(f, vf, result)) {
            result.addRef();
            tstate.dropReference(vf);
          }
        }
        return result;
      }
    }
    return v;
  }

  @Override
  public String toString() {
    return name;
  }
}
