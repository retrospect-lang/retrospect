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

import org.retrolang.code.Block;
import org.retrolang.code.CodeBuilder;
import org.retrolang.code.CodeValue;
import org.retrolang.code.FutureBlock;
import org.retrolang.code.Register;
import org.retrolang.impl.BaseType.StackEntryType;
import org.retrolang.impl.Template.NumVar;
import org.retrolang.impl.Template.RefVar;
import org.retrolang.impl.TemplateBuilder.CompoundBase;
import org.retrolang.util.Bits;
import org.retrolang.util.SizeOf;

/// Frames using this FrameLayout represent the compound value described by the template, with
/// variable values supplied by the Frame's fields.
public class RecordLayout extends FrameLayout {
  /// The value of `alloc.nextPtr()` after our VarAllocator finished visiting each top-level
  /// element.
  ///
  /// For each refVar `r` in `template.element(i)`, `r.index < ptrEnd[i]` and `r.index >= (i == 0) ?
  /// 0 : ptrEnd[i - 1]`.
  ///
  /// Null if [#baseType] is a StackEntryType (those templates use a special allocation process).
  private final int[] ptrEnd;

  /// The minimum length of a `byte[]` required to hold the numeric vars, rounded up to the nearest
  /// multiple of 4.
  private final int numericsByteSize;

  /// Builds a template with the given builder, and creates a RecordLayout using the result.
  static RecordLayout newFromBuilder(Scope scope, TemplateBuilder builder) {
    VarAllocator allocator = new VarAllocator().setDropToBeSetFromUnions();
    Template.Compound template = (Template.Compound) builder.build(allocator);
    RecordLayout result = newWithAllocator(scope, template, allocator);
    scope.evolver.recordNewLayout(result);
    return result;
  }

  /// Creates a RecordLayout from a template and the allocator that was used to build it.
  ///
  /// Should only be called directly by the Evolver; other callers should use [#newFromBuilder].
  static RecordLayout newWithAllocator(
      Scope scope, Template.Compound template, VarAllocator alloc) {
    FrameAccess frameAccess = FrameAccess.select(alloc.numInts(), alloc.nextPtr(), alloc);
    int[] ptrEnd = null;
    if (scope != null) {
      assert !containsToBeSet(template);
      ptrEnd = new int[template.baseType.size()];
      int end = 0;
      for (int i = 0; i < ptrEnd.length; i++) {
        end = 1 + maxRefVarIndex(template.element(i), end);
        ptrEnd[i] = end;
      }
      assert end == alloc.nextPtr();
    } else {
      assert template.baseType instanceof StackEntryType;
    }
    return new RecordLayout(template, scope, frameAccess, alloc, ptrEnd);
  }

  /// Creates a RecordLayout for a StackEntryType. A frame with this layout cannot be used as a
  /// Retrospect-language value, will never be evolved, and does not support modification.
  static RecordLayout newForStackEntry(Template.Compound template, VarAllocator alloc) {
    return newWithAllocator(null, template, alloc);
  }

  private RecordLayout(
      Template.Compound template,
      Scope scope,
      FrameAccess frameAccess,
      VarAllocator alloc,
      int[] ptrEnd) {
    super(template, scope, template.baseType, frameAccess);
    this.ptrEnd = ptrEnd;
    numericsByteSize = alloc.numericsByteSize();
  }

  @Override
  Template elementTemplate(int index) {
    return template.element(index);
  }

  @Override
  int numVarIndexLimit() {
    return numericsByteSize;
  }

  @Override
  int refVarIndexLimit() {
    return ptrEnd[ptrEnd.length - 1];
  }

  @Override
  FrameLayout addValueImpl(Value v) {
    if (v.baseType() == template.baseType()) {
      return evolveTemplate(template.toBuilder().addImpl(v));
    } else {
      return evolveToVArray(Template.EMPTY.addElements(v));
    }
  }

  @Override
  FrameLayout merge(CompoundBase compound) {
    if (compound.baseType == template.baseType()) {
      return evolveTemplate(template.toBuilder().mergeImpl(compound));
    } else {
      return evolveToVArray(compound.mergeElementsInto(Template.EMPTY));
    }
  }

  @Override
  FrameLayout evolveElement(int index, Value newElement) {
    return evolveTemplate(((Template.Compound) template).addToElement(index, newElement));
  }

  @Override
  public FrameLayout evolveElements(int start, int end, Value newElement) {
    CompoundBase newCompound = (Template.Compound) template;
    for (int i = start; i < end; i++) {
      newCompound = newCompound.addToElement(i, newElement);
    }
    return evolveTemplate(newCompound);
  }

  private FrameLayout evolveTemplate(TemplateBuilder newTemplate) {
    return (newTemplate == template) ? this : scope.evolver.evolve(this, newTemplate, false);
  }

  /// Evolves this RecordLayout to a new VArrayLayout that can store the elements of this layout's
  /// template and the given element.
  FrameLayout evolveToVArray(TemplateBuilder element) {
    return scope.evolver.evolve(this, element, true);
  }

  @Override
  long sizeOf(int numElements) {
    return frameAccess.byteSize();
  }

  @Override
  @RC.Out
  public Frame alloc(TState tstate, int size) {
    Frame result = frameAccess.alloc(tstate);
    result.layoutOrReplacement = this;
    return result;
  }

  /// Returns a CodeValue that calls [#alloc] on this RecordLayout.
  CodeValue emitAlloc(CodeGen codeGen) {
    return emitAlloc(codeGen.cb);
  }

  /// Returns a CodeValue that calls [#alloc] on this RecordLayout.
  CodeValue emitAlloc(CodeBuilder cb) {
    CodeValue result = frameAccess.alloc(CodeGen.tstateRegister(cb));
    return Frame.SET_LAYOUT_OR_REPLACEMENT_AND_RETURN.resultWithInfo(
        notSharedInfo, result, CodeValue.of(this));
  }

  @Override
  @RC.Out
  Frame duplicate(TState tstate, Frame f) {
    assert f.layout() == this;
    Frame result = FrameClass.duplicate(f, tstate);
    result.layoutOrReplacement = this;
    return result;
  }

  @Override
  long bytesForDuplicate(Frame f) {
    assert f.layout() == this;
    return frameAccess.byteSize();
  }

  @Override
  int numElements(Frame f) {
    return baseType().size();
  }

  @Override
  void clearElement(TState tstate, Frame f, int index) {
    clearElements(tstate, f, index, index + 1);
  }

  private int ptrStart(int i) {
    return (i == 0) ? 0 : ptrEnd[i - 1];
  }

  private void clearElements(TState tstate, Frame f, int start, int end) {
    int pStart = ptrStart(start);
    int pEnd = ptrEnd[end - 1];
    for (int i = pStart; i < pEnd; i++) {
      tstate.dropValue((Value) frameAccess.takeX(f, i));
    }
  }

  @Override
  void emitClearElement(CodeGen codeGen, CodeValue f, CodeValue index) {
    if (index instanceof CodeValue.Const) {
      int i = index.iValue();
      emitClearElements(codeGen, f, i, i + 1);
    } else if (refVarIndexLimit() != 0) {
      CodeValue iReg = codeGen.materialize(index, int.class);
      FutureBlock done = new FutureBlock();
      codeGen.emitSwitch(
          iReg,
          Bits.fromPredicate(ptrEnd.length - 1, i -> ptrStart(i) != ptrEnd[i]),
          i -> {
            emitClearElements(codeGen, f, i, i + 1);
            codeGen.cb.branchTo(done);
          });
      codeGen.cb.mergeNext(done);
    }
  }

  private void emitClearElements(CodeGen codeGen, CodeValue f, int start, int end) {
    int pStart = ptrStart(start);
    int pEnd = ptrEnd[end - 1];
    for (int i = pStart; i < pEnd; i++) {
      TState.DROP_VALUE_OP
          .block(codeGen.tstateRegister(), frameAccess.takeX(f, i))
          .addTo(codeGen.cb);
    }
  }

  @Override
  boolean setElement(TState tstate, Frame f, int index, Value newElement) {
    if (newElement == Core.TO_BE_SET
        || template.element(index).setValue(tstate, newElement, asVarSink(f))) {
      return true;
    }
    clearElement(tstate, f, index);
    return false;
  }

  @Override
  void emitSetElement(CodeGen codeGen, CodeValue f, CodeValue index, Template newElement) {
    CopyEmitter emitter = copyTo(f);
    if (index instanceof CodeValue.Const) {
      emitter.emit(
          codeGen, storePlan(newElement, template.element(index.iValue())), codeGen.escapeLink());
      return;
    }
    FutureBlock done = new FutureBlock();
    codeGen.emitSwitch(
        index,
        0,
        baseType().size() - 1,
        i -> {
          emitter.emit(codeGen, storePlan(newElement, template.element(i)), codeGen.escapeLink());
          codeGen.cb.branchTo(done);
        });
    codeGen.cb.setNext(done);
  }

  @Override
  public boolean setElements(TState tstate, Frame f, int start, int end, Value newElement) {
    assert start < end && newElement != Core.TO_BE_SET;
    Template.VarSink sink = asVarSink(f);
    for (int i = start; i < end; i++) {
      if (!template.element(i).setValue(tstate, newElement, sink)) {
        clearElements(tstate, f, start, i);
        return false;
      }
    }
    return true;
  }

  @Override
  CopyEmitter copyFrom(Register frame, int index) {
    return new CopyEmitter() {
      @Override
      CodeValue getSrcVar(CodeGen codeGen, Template t) {
        return codeValue(t, frame);
      }
    };
  }

  /// Returns a CopyEmitter that sets fields in a frame with this layout.
  CopyEmitter copyTo(CodeValue f) {
    return new CopyEmitter() {
      @Override
      void setDstVar(CodeGen codeGen, Template t, CodeValue v) {
        setCodeValue(t, f, v).addTo(codeGen.cb);
      }
    };
  }

  /// Returns an optimized [CopyPlan] that sets the fields referred to by `dst` from the registers
  /// referred to by `src`.
  CopyPlan storePlan(Template src, Template dst) {
    CopyPlan plan = CopyPlan.create(src, dst, true);
    return CopyOptimizer.optimize(plan, this, CopyOptimizer.Policy.NUM_VARS_ARE_BYTE_OFFSETS);
  }

  /// Given a NumVar or RefVar in this layout's template and a CodeValue for a Frame with this
  /// layout, return a CodeValue for the NumVar or RefVar's value.
  private CodeValue codeValue(Template t, CodeValue frame) {
    if (t instanceof NumVar numVar) {
      int pos = numVar.index;
      return switch (numVar.encoding) {
        case UINT8 -> frameAccess.getB(frame, pos);
        case INT32 -> frameAccess.getI(frame, pos);
        case FLOAT64 -> frameAccess.getD(frame, pos);
      };
    } else {
      RefVar refVar = (RefVar) t;
      return frameAccess.getValue(frame, refVar.index);
    }
  }

  @Override
  boolean equals(Frame f, Value other) {
    return template.baseType().equalValues(f, other);
  }

  @Override
  @RC.Out
  Value element(Frame f, int i) {
    return template.element(i).getValue(TState.get(), asVarSource(f, false));
  }

  @Override
  Value peekElement(Frame f, int i, boolean mayBeUninitialized) {
    return template.element(i).peekValue(asVarSource(f, mayBeUninitialized));
  }

  /// Given a NumVar or RefVar from this RecordLayout's template, returns a Block that will set that
  /// field in the given frame to `v`.
  Block setCodeValue(Template t, CodeValue frame, CodeValue v) {
    if (t instanceof NumVar numVar) {
      int pos = numVar.index;
      return switch (numVar.encoding) {
        case UINT8 -> frameAccess.setB(frame, pos, v);
        case INT32 -> frameAccess.setI(frame, pos, v);
        case FLOAT64 -> frameAccess.setD(frame, pos, v);
      };
    } else {
      RefVar refVar = (RefVar) t;
      return frameAccess.setX(frame, refVar.index, v);
    }
  }

  @Override
  String toString(Frame f) {
    return String.valueOf(template.peekValue(asVarSource(f, true)));
  }

  Template.VarSource asVarSource(Frame f, boolean mayBeUninitialized) {
    assert f.layout() == this;
    return new Template.VarSource() {
      @Override
      public int getB(int pos) {
        return frameAccess.getB(f, pos);
      }

      @Override
      public int getI(int pos) {
        return frameAccess.getI(f, pos);
      }

      @Override
      public double getD(int pos) {
        return frameAccess.getD(f, pos);
      }

      @Override
      public Value getValue(int index) {
        return frameAccess.getValue(f, index);
      }

      @Override
      public boolean numVarsMayBeUninitialized() {
        return mayBeUninitialized;
      }
    };
  }

  Template.VarSink asVarSink(Frame f) {
    assert f.layoutOrReplacement == this;
    return new Template.VarSink() {
      @Override
      public void setB(int pos, int value) {
        frameAccess.setB(f, pos, value);
      }

      @Override
      public void setI(int pos, int value) {
        frameAccess.setI(f, pos, value);
      }

      @Override
      public void setD(int pos, double value) {
        frameAccess.setD(f, pos, value);
      }

      @Override
      public void setValue(int index, @RC.In Value value) {
        assert frameAccess.getX(f, index) == null;
        frameAccess.setX(f, index, value);
      }
    };
  }

  /// Returns the largest index of any RefVar in the given template, or `start - 1` if there is
  /// none. Assumes that the RefVar indices were assigned by our VarAllocator (i.e. that they are in
  /// increasing order) and that they are all greater than or equal to `start`.
  private static int maxRefVarIndex(Template template, int start) {
    return switch (template) {
      case Template.Compound compound -> {
        // Since we assume that RefVar indices were assigned in increasing order, we can look
        // backwards through the elements until we find one.
        for (int i = compound.baseType.size() - 1; i >= 0; i--) {
          int result = maxRefVarIndex(compound.element(i), start);
          if (result >= start) {
            yield result;
          }
        }
        yield start - 1;
      }
      case Template.RefVar rv -> {
        assert rv.index >= start;
        yield rv.index;
      }
      case Template.Union union -> {
        if (union.untagged != null) {
          yield maxRefVarIndex(union.untagged, start);
        }
        // Since each choice assigns RefVar indices independently, we have to check all of them and
        // pick the largest.
        int max = start - 1;
        for (int i = 0; i < union.numChoices(); i++) {
          max = Math.max(max, maxRefVarIndex(union.choice(i), start));
        }
        yield max;
      }
      default -> {
        assert template instanceof Template.Empty
            || template instanceof Template.Constant
            || template instanceof Template.NumVar;
        yield start - 1;
      }
    };
  }

  /// RecordLayout's VarAllocator assigns sequential indices for RefVars, but NumVar indices are
  /// (encoding-scaled) offsets into a block of bytes.
  static class VarAllocator implements TemplateBuilder.VarAllocator {

    /// Allocate doubles so that they are aligned when byte indices are interpreted as offsets in a
    /// `byte[]`.
    static final int D_OFFSET = SizeOf.UNALIGNED_ARRAY_BYTES;

    /// The offset at which the next uint8 var could be assigned, or -1 if [#setUpgradeSubInts] has
    /// been called.
    private int nextB;

    /// The offset at which the next int32 var could be assigned.
    private int nextI;

    /// The offset at which the next float64 var could be assigned.
    private int nextD;

    // The not-yet-allocated bytes are the union of
    //   - the rest of the int containing nextB (if nextB >= 0), i.e. [nextB .. (nextB & ~3) + 3]
    //   - the int at nextI, i.e. [nextI .. nextI + 3]
    //   - everything from nextD onward, i.e. [nextD ..]
    //
    // Those ranges may or may not overlap.

    /// The index of the next refvar.
    private int nextX;

    private boolean dropToBeSetFromUnions = false;

    /// Creates a VarAllocator that will allocate doubles at offsets [#D_OFFSET], [#D_OFFSET] + 8,
    /// [#D_OFFSET] + 16, etc.
    VarAllocator() {
      this(D_OFFSET);
    }

    /// Creates a VarAllocator that will allocate doubles at offsets `dOffset`, `dOffset + 8`,
    /// `dOffset + 16`, etc.
    ///
    /// `dOffset` must be 0 or 4.
    VarAllocator(int dOffset) {
      assert dOffset == 0 || dOffset == 4;
      nextD = dOffset;
    }

    private VarAllocator(VarAllocator toDuplicate) {
      nextB = toDuplicate.nextB;
      nextI = toDuplicate.nextI;
      nextD = toDuplicate.nextD;
      nextX = toDuplicate.nextX;
      dropToBeSetFromUnions = toDuplicate.dropToBeSetFromUnions;
    }

    /// Should only be called on a newly-allocated VarAllocator; marks this allocator so that any
    /// call to allocate a NumVar with encoding smaller than an INT32 will allocate an INT32.
    /// Returns this.
    VarAllocator setUpgradeSubInts() {
      assert nextB == 0 && nextI == 0 && (nextD & ~4) == 0 && nextX == 0;
      nextB = -1;
      return this;
    }

    /// Should only be called on a newly-allocated VarAllocator; indicates that this allocator
    /// should not create templates containing [Core#TO_BE_SET]. Returns this.
    VarAllocator setDropToBeSetFromUnions() {
      assert nextB <= 0 && nextI == 0 && (nextD & ~4) == 0 && nextX == 0;
      dropToBeSetFromUnions = true;
      return this;
    }

    @Override
    public boolean dropToBeSetFromUnions() {
      return dropToBeSetFromUnions;
    }

    /// Returns true if this allocator was created with a `dOffset` of 0, i.e. doubles have offsets
    /// that are multiples of 8.
    boolean doublesAligned() {
      return (nextD & 4) == 0;
    }

    /// Returns true if nextB, nextI, and nextD are related as expected. Used only for assertions.
    private boolean invariant() {
      // nextB <= nextI <= nextD
      // nextI and nextD are int-aligned
      // if nextB != nextI, nextB is not int-aligned
      // if nextI != nextD, nextI does not have the same double-alignment as nextD
      return nextI >= nextB
          && nextD >= nextI
          && (nextI & 3) == 0
          && (nextD & 3) == 0
          && (nextB == nextI || (nextB & 3) != 0)
          && (nextI == nextD || (nextI & 7) != (nextD & 7));
    }

    private boolean upgradeSubInts() {
      return nextB < 0;
    }

    /// Returns the minimum length of a `byte[]` required to hold the numeric vars, rounded up to
    /// the nearest multiple of 4.
    int numericsByteSize() {
      // If nextD is only greater than nextI because of alignment requirements, we can use nextI;
      // otherwise we have to use nextD.
      int byteSize = (nextI + 4 == nextD) ? nextI : nextD;
      assert (byteSize & 3) == 0;
      return byteSize;
    }

    /// Returns the minimum number of ints required to hold the numeric vars. This may be less than
    /// than [#numericsByteSize()] divided by 4, since it may omit an unused int that is not at the
    /// end of the allocation.
    int numInts() {
      // If nextI is less than nextD, there is exactly one unused block of 4 bytes.
      return (nextD >> 2) - ((nextI == nextD) ? 0 : 1);
    }

    /// Returns the offset that would be assigned if an additional INT32 NumVar were allocated.
    int nextInt() {
      return nextI;
    }

    /// Returns the offset that would be assigned if an additional FLOAT64 NumVar were allocated.
    int nextDouble() {
      return nextD;
    }

    /// Returns the minimum nPtrs required for a Frame to hold these vars.
    int nextPtr() {
      return nextX;
    }

    @Override
    public NumVar allocNumVar(NumVar forEncoding) {
      assert invariant();
      if (forEncoding.encoding == NumEncoding.UINT8 && upgradeSubInts()) {
        forEncoding = NumVar.INT32;
      }
      int offset;
      // In addition to advancing the offset for the type we're allocating, we may have to advance
      // the offsets of other types to avoid overlap.
      switch (forEncoding.encoding) {
        case UINT8 -> {
          assert !upgradeSubInts();
          offset = nextB;
          if (nextI == offset) {
            if (nextI == nextD) {
              nextI += 4;
              nextD += 8;
            } else {
              nextI = nextD;
            }
          }
          nextB = ((nextB & 3) != 3) ? nextB + 1 : nextI;
        }
        case INT32 -> {
          offset = nextI;
          if (nextI == nextD) {
            nextI += 4;
            nextD += 8;
          } else {
            nextI = nextD;
          }
          if (nextB == offset) {
            assert !upgradeSubInts();
            nextB = nextI;
          }
        }
        case FLOAT64 -> {
          offset = nextD;
          nextD += 8;
          if (nextI == offset) {
            nextI = nextD;
          }
          if (nextB == offset) {
            assert !upgradeSubInts();
            nextB = nextD;
          }
        }
        default -> throw new AssertionError();
      }
      assert invariant();
      return forEncoding.withIndex(offset);
    }

    @Override
    public int allocRefVar() {
      return nextX++;
    }

    @Override
    public VarAllocator duplicate() {
      return new VarAllocator(this);
    }

    @Override
    public void resetTo(TemplateBuilder.VarAllocator otherAllocator) {
      VarAllocator other = (VarAllocator) otherAllocator;
      assert this.dropToBeSetFromUnions == other.dropToBeSetFromUnions;
      this.nextB = other.nextB;
      this.nextI = other.nextI;
      this.nextD = other.nextD;
      this.nextX = other.nextX;
    }

    @Override
    public void union(TemplateBuilder.VarAllocator otherAllocator) {
      VarAllocator other = (VarAllocator) otherAllocator;
      int newNextD = Math.max(this.nextD, other.nextD);
      int newNextI;
      if (this.nextI == other.nextI || this.nextI >= other.nextD) {
        newNextI = this.nextI;
      } else if (other.nextI >= this.nextD) {
        newNextI = other.nextI;
      } else {
        newNextI = newNextD;
      }
      assert upgradeSubInts() == other.upgradeSubInts();
      if (!upgradeSubInts()) {
        int nextBint = this.nextB & ~3;
        int otherNextBint = other.nextB & ~3;
        if (nextBint == otherNextBint) {
          this.nextB = Math.max(this.nextB, other.nextB);
        } else if (nextBint == other.nextI || nextBint >= other.nextD) {
          // keep it
        } else if (otherNextBint == this.nextI || otherNextBint >= this.nextD) {
          this.nextB = other.nextB;
        } else {
          this.nextB = newNextI;
        }
      }
      this.nextI = newNextI;
      this.nextD = newNextD;
      this.nextX = Math.max(this.nextX, other.nextX);
      assert invariant();
    }

    @Override
    public String toString() {
      // This is only intended to be useful for tests
      if (upgradeSubInts()) {
        return String.format("%si-%sd-%sx", nextI, nextD, nextX);
      } else {
        return String.format("%sb-%si-%sd-%sx", nextB, nextI, nextD, nextX);
      }
    }
  }
}
