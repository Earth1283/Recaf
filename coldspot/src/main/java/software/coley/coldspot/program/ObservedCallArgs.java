package software.coley.coldspot.program;

import jakarta.annotation.Nonnull;
import jakarta.annotation.Nullable;
import software.coley.coldspot.heap.ColdHeap;
import software.coley.coldspot.heap.HeapObject;
import software.coley.coldspot.value.ColdValue;
import software.coley.coldspot.value.Provenance;
import software.coley.coldspot.value.ValueKind;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;

/**
 * Heap-independent summary of argument values observed across call sites to a method.
 */
public final class ObservedCallArgs {
	private final List<ColdValue> values;
	private final List<String> constantStrings;

	public ObservedCallArgs(@Nonnull List<ColdValue> values, @Nonnull List<String> constantStrings) {
		if (values.size() != constantStrings.size()) {
			throw new IllegalArgumentException("values and constantStrings must have equal size");
		}
		this.values = Collections.unmodifiableList(values);
		this.constantStrings = Collections.unmodifiableList(constantStrings);
	}

	@Nonnull
	public List<ColdValue> values() {
		return values;
	}

	@Nonnull
	public List<String> constantStrings() {
		return constantStrings;
	}

	public int size() {
		return values.size();
	}

	public boolean hasAnyRefinement() {
		for (int i = 0; i < values.size(); i++) {
			if (constantStrings.get(i) != null) {
				return true;
			}
			ColdValue v = values.get(i);
			if (!(v instanceof ColdValue.UnknownValue u) || u.nonNull()) {
				return true;
			}
		}
		return false;
	}

	@Nonnull
	public static ObservedCallArgs fromCallSite(@Nonnull List<ColdValue> args, @Nonnull ColdHeap heap) {
		List<ColdValue> sanitized = new ArrayList<>(args.size());
		List<String> strings = new ArrayList<>(args.size());
		for (ColdValue arg : args) {
			if (arg instanceof ColdValue.ObjectRef ref) {
				HeapObject obj = heap.getObject(ref.heapId());
				if (obj instanceof HeapObject.HeapString hs) {
					sanitized.add(new ColdValue.UnknownValue(ValueKind.REFERENCE, "java/lang/String", true, Provenance.EMPTY));
					strings.add(hs.value());
				} else {
					sanitized.add(new ColdValue.UnknownValue(ValueKind.REFERENCE, ref.internalType(), true, Provenance.EMPTY));
					strings.add(null);
				}
			} else {
				sanitized.add(arg.withProvenance(Provenance.EMPTY));
				strings.add(null);
			}
		}
		return new ObservedCallArgs(sanitized, strings);
	}

	@Nonnull
	public static ObservedCallArgs join(@Nonnull ObservedCallArgs a, @Nonnull ObservedCallArgs b) {
		if (a.size() != b.size()) {
			return a;
		}
		int n = a.size();
		List<ColdValue> joinedVals = new ArrayList<>(n);
		List<String> joinedStrings = new ArrayList<>(n);
		for (int i = 0; i < n; i++) {
			joinedVals.add(ColdValue.join(a.values.get(i), b.values.get(i)));
			String sa = a.constantStrings.get(i);
			String sb = b.constantStrings.get(i);
			joinedStrings.add(sa != null && Objects.equals(sa, sb) ? sa : null);
		}
		return new ObservedCallArgs(joinedVals, joinedStrings);
	}

	@Nonnull
	public List<ColdValue> materializeIntoHeap(@Nonnull ColdHeap heap) {
		List<ColdValue> out = new ArrayList<>(values.size());
		for (int i = 0; i < values.size(); i++) {
			String s = constantStrings.get(i);
			if (s != null) {
				HeapObject.HeapString hs = heap.newString(s);
				out.add(new ColdValue.ObjectRef(hs.id(), "java/lang/String", Provenance.EMPTY));
			} else {
				out.add(values.get(i));
			}
		}
		return out;
	}

	@Override
	public boolean equals(@Nullable Object o) {
		if (this == o) return true;
		if (!(o instanceof ObservedCallArgs other)) return false;
		return values.equals(other.values) && constantStrings.equals(other.constantStrings);
	}

	@Override
	public int hashCode() {
		return Objects.hash(values, constantStrings);
	}
}
