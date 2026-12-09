# ColdSpot

> **The JVM That Refuses To Warm Up.**
>
> *"HotSpot compiles your hot loops into native machine code. ColdSpot stares directly at your obfuscated bytecode, whispers 'no,' and runs it in an ice-cold abstract sandbox until your string decryptor confesses."*

---

## What Is This?

**ColdSpot** is a sandboxed, partial-evaluating / abstract JVM bytecode interpreter written in Java 22 on top of ASM — which means we are literally running a fake JVM inside HotSpot so HotSpot can JIT-compile ColdSpot while ColdSpot refuses to JIT-compile anything.

Why? Because obfuscators love:
- Multi-method XOR / char-array string decryptors
- `<clinit>` lookup-table rituals
- Opaque predicates that pretend `((x * 2) & 1) == 1` might someday be true
- Spawning 47 helper methods to compute `"hello"`

Normal intraprocedural dataflow gives up at the first `INVOKESTATIC`. Loading untrusted classes into your real JVM is a great way to get your SSH keys exfiltrated. ColdSpot sits in the middle: it steps *into* helper methods inside a sealed, budgeted virtual heap, tracks a **value lattice + provenance DAG**, and hands you back receipts.

---

## Features

1. **Value Lattice (`ColdValue`)**
   - Concrete primitives (`ConcreteInt`, `ConcreteLong`, `ConcreteFloat`, `ConcreteDouble`), `NullRef`, `ObjectRef`, and `UnknownValue`.
   - Sound lattice `join`: identical concrete values stay concrete; diverging paths widen to `UnknownValue` with merged provenance.
2. **Provenance Tracking & Interprocedural Slicing (`InterproceduralSlicer`)**
   - Every stack slot, local variable, array element, and field carries an immutable `Provenance` DAG of `InstructionSite`s.
   - Ask `InterproceduralSlicer.sliceReturnValue(result)` or `sliceAt(result, site)` and get the exact cross-method backward slice that produced a value, leaving unrelated dead/decoy methods out of the slice.
3. **Interprocedural Constant Folding (`ConstantFoldingPass`)**
   - When a method call (`INVOKESTATIC` / `INVOKEVIRTUAL`) provably evaluates to a constant primitive or `String`, ColdSpot pops the arguments and replaces the call with `ICONST`/`BIPUSH`/`SIPUSH`/`LDC`.
4. **Sound Dead-Branch Elimination (`DeadBranchEliminationPass`)**
   - Tracks `BranchOutcome` (`ALWAYS_TAKEN`, `ALWAYS_FALLTHROUGH`, `BOTH`) across abstract/concrete paths.
   - Rewrites proven-constant conditional jumps into `GOTO` or removes them, then prunes unreachable instructions and dead `TryCatchBlockNode`s.
5. **Sandboxed Heap + `<clinit>` + Pure JDK Shims**
   - Virtualized `ColdHeap` (instances, arrays, strings, `StringBuilder`s, static fields) with copy-on-fork for unknown branches.
   - Automatic, cycle-guarded `<clinit>` execution on first class touch.
   - Whitelisted pure JDK shims (`Object.<init>`, `String`, `StringBuilder`, `Math`, `Integer`, `Long`, `Character`, `System.arraycopy`) — no network, no filesystem, no `Runtime.exec()`.
6. **Termination Budgets (`ColdConfig`)**
   - Hard caps on total steps (`maxSteps`), call depth (`maxCallDepth`), and per-branch visits (`maxBranchVisits`). Infinite loops hit the wall and mark `truncatedByBudget = true`, so unsound optimizations are refused.

---

## Quick Usage

```java
MapClassResolver resolver = new MapClassResolver();
resolver.addClass(MyObfuscatedClass.class);

ColdSpotVm vm = new ColdSpotVm(resolver, ColdConfig.DEFAULT);
ExecutionResult result = vm.analyzeMethod(classNode, methodNode);

// 1. Interprocedural backward slice of the return value
Set<InstructionSite> slice = InterproceduralSlicer.sliceReturnValue(result);

// 2. Fold proven-constant method calls (e.g. string decryptors)
int folded = new ConstantFoldingPass().fold(classNode, methodNode, result);

// 3. Eliminate proven-dead branches & unreachable bytecode
int pruned = new DeadBranchEliminationPass().eliminate(classNode, methodNode, result);
```

---

## Non-Goals (For Now)

- Running Minecraft at 60 FPS inside ColdSpot.
- Implementing all of `java.desktop`, `sun.misc.Unsafe`, or `invokedynamic` lambda metafactories on day one.
- Replacing HotSpot. Please do not deploy ColdSpot in production as your application runtime unless you enjoy suffering.
