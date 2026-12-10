package software.coley.coldspot.value;

import jakarta.annotation.Nonnull;
import jakarta.annotation.Nullable;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * Immutable provenance DAG node recording which {@link InstructionSite} produced a value
 * and which upstream provenance nodes it depends on.
 */
public final class Provenance {
	/**
	 * Empty provenance with no origin and no dependencies.
	 */
	public static final Provenance EMPTY = new Provenance(null, List.of());

	@Nullable
	private final InstructionSite origin;
	@Nonnull
	private final List<Provenance> dependencies;
	private final int hash;

	public Provenance(@Nullable InstructionSite origin, @Nonnull List<Provenance> dependencies) {
		this.origin = origin;
		this.dependencies = List.copyOf(dependencies);
		int h = Objects.hashCode(origin);
		for (Provenance dep : this.dependencies) {
			h = 31 * h + dep.hash;
		}
		this.hash = h;
	}

	@Nullable
	public InstructionSite origin() {
		return origin;
	}

	@Nonnull
	public List<Provenance> dependencies() {
		return dependencies;
	}

	/**
	 * Creates a provenance node for {@code origin} with the given upstream dependencies.
	 *
	 * @param origin
	 * 		Producing instruction site.
	 * @param deps
	 * 		Upstream operand/input provenances.
	 *
	 * @return New provenance node.
	 */
	@Nonnull
	public static Provenance of(@Nonnull InstructionSite origin, @Nonnull Provenance... deps) {
		List<Provenance> filtered = new ArrayList<>(deps.length);
		for (Provenance dep : deps) {
			if (dep != EMPTY && (dep.origin != null || !dep.dependencies.isEmpty())) {
				filtered.add(dep);
			}
		}
		return new Provenance(origin, filtered);
	}

	/**
	 * Merges two provenance DAGs (e.g., at a control-flow join or multi-operand combine).
	 *
	 * @param a
	 * 		First provenance.
	 * @param b
	 * 		Second provenance.
	 *
	 * @return Merged provenance.
	 */
	@Nonnull
	public static Provenance merge(@Nonnull Provenance a, @Nonnull Provenance b) {
		if (a == b)
			return a;
		if (a == EMPTY || (a.origin == null && a.dependencies.isEmpty()))
			return b;
		if (b == EMPTY || (b.origin == null && b.dependencies.isEmpty()))
			return a;
		if (a.equals(b))
			return a;
		return new Provenance(null, List.of(a, b));
	}

	/**
	 * Collects all non-null {@link InstructionSite}s reachable from this provenance node.
	 *
	 * @return Ordered set of contributing instruction sites.
	 */
	@Nonnull
	public Set<InstructionSite> collectSlice() {
		Set<InstructionSite> sites = new LinkedHashSet<>();
		Set<Provenance> visited = Collections.newSetFromMap(new IdentityHashMap<>());
		ArrayDeque<Provenance> queue = new ArrayDeque<>();
		queue.add(this);
		visited.add(this);
		while (!queue.isEmpty()) {
			Provenance current = queue.poll();
			if (current.origin != null) {
				sites.add(current.origin);
			}
			for (Provenance dep : current.dependencies) {
				if (visited.add(dep)) {
					queue.add(dep);
				}
			}
		}
		return sites;
	}

	@Override
	public int hashCode() {
		return hash;
	}

	@Override
	public boolean equals(Object o) {
		if (this == o)
			return true;
		if (!(o instanceof Provenance other) || this.hash != other.hash)
			return false;
		IdentityHashMap<Provenance, Set<Provenance>> seen = new IdentityHashMap<>();
		ArrayDeque<Provenance> leftQueue = new ArrayDeque<>();
		ArrayDeque<Provenance> rightQueue = new ArrayDeque<>();
		leftQueue.add(this);
		rightQueue.add(other);
		while (!leftQueue.isEmpty()) {
			Provenance a = leftQueue.poll();
			Provenance b = rightQueue.poll();
			if (a == b)
				continue;
			if (a.hash != b.hash || !Objects.equals(a.origin, b.origin))
				return false;
			int size = a.dependencies.size();
			if (size != b.dependencies.size())
				return false;
			Set<Provenance> paired = seen.computeIfAbsent(a, k -> Collections.newSetFromMap(new IdentityHashMap<>()));
			if (!paired.add(b))
				continue;
			for (int i = 0; i < size; i++) {
				leftQueue.add(a.dependencies.get(i));
				rightQueue.add(b.dependencies.get(i));
			}
		}
		return true;
	}

	@Override
	public String toString() {
		return "Provenance[origin=" + origin + ", deps=" + dependencies.size() + "]";
	}
}
