package software.coley.coldspot;

import org.junit.jupiter.api.Test;
import org.objectweb.asm.Type;
import software.coley.coldspot.heap.ColdHeap;
import software.coley.coldspot.heap.FieldKey;
import software.coley.coldspot.heap.HeapObject;
import software.coley.coldspot.value.ColdValue;
import software.coley.coldspot.value.Provenance;
import software.coley.coldspot.vm.ColdConfig;
import software.coley.coldspot.vm.ColdSpotVm;
import software.coley.coldspot.vm.ExecutionResult;
import software.coley.coldspot.vm.MapClassResolver;

import java.io.IOException;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class ColdSpotInterpreterTest {

	@Test
	void seededConstantsAreIsolatedAcrossHeapCopies() {
		FieldKey tag = new FieldKey("Example", "TAG", "Ljava/lang/String;");
		FieldKey number = new FieldKey("Example", "NUMBER", "I");
		ColdHeap initial = ColdHeap.withStaticConstants(Map.of(tag, "original", number, 7));
		ColdHeap path = initial.copy();
		ColdValue.ObjectRef tagRef = (ColdValue.ObjectRef) path.getStaticField(tag);

		assertThat(path.newString("new").id()).isGreaterThan(tagRef.heapId());
		path.replaceObject(tagRef.heapId(), new HeapObject.HeapString(tagRef.heapId(), "changed"));
		path.putStaticField(number, new ColdValue.ConcreteInt(42, Provenance.EMPTY));

		ColdHeap fork = path.copy();
		assertThat(fork.getObject(tagRef.heapId())).isEqualTo(new HeapObject.HeapString(tagRef.heapId(), "changed"));
		assertThat(fork.getStaticField(number)).isEqualTo(new ColdValue.ConcreteInt(42, Provenance.EMPTY));
		assertThat(initial.getObject(tagRef.heapId())).isEqualTo(new HeapObject.HeapString(tagRef.heapId(), "original"));
		assertThat(initial.getStaticField(number)).isEqualTo(new ColdValue.ConcreteInt(7, Provenance.EMPTY));
	}

	static class SampleFixtures {
		private static final int[] TABLE = new int[4];

		static {
			for (int i = 0; i < TABLE.length; i++) {
				TABLE[i] = (i + 1) * 10;
			}
		}

		private int acc;

		SampleFixtures(int initial) {
			this.acc = initial;
		}

		void add(int delta) {
			this.acc += delta;
		}

		static int arithmeticAndLoop(int n) {
			int sum = 0;
			for (int i = 1; i <= n; i++) {
				sum += (i ^ 3) & 0xFF;
			}
			return sum;
		}

		static int readStaticTable(int idx) {
			return TABLE[idx];
		}

		static int useInstanceFields(int start, int delta) {
			SampleFixtures obj = new SampleFixtures(start);
			obj.add(delta);
			return obj.acc * 2;
		}

		static String stringAndBuilder(String prefix, int count) {
			StringBuilder sb = new StringBuilder(prefix);
			sb.append('-');
			sb.append(count);
			return sb.toString().replace('-', ':');
		}

		static int arrayCopySum() {
			int[] src = new int[]{3, 5, 7};
			int[] dst = new int[3];
			System.arraycopy(src, 0, dst, 0, 3);
			return dst[0] + dst[1] + dst[2];
		}

		static int infiniteLoop() {
			int i = 0;
			while (true) {
				i++;
			}
		}
	}

	private ColdSpotVm createVm() throws IOException {
		MapClassResolver resolver = new MapClassResolver();
		resolver.addClass(SampleFixtures.class);
		return new ColdSpotVm(resolver, ColdConfig.DEFAULT);
	}

	private static String internalName(Class<?> clazz) {
		return Type.getInternalName(clazz);
	}

	@Test
	void executesArithmeticAndLoop() throws IOException {
		ColdSpotVm vm = createVm();
		ExecutionResult result = vm.execute(
				internalName(SampleFixtures.class),
				"arithmeticAndLoop",
				"(I)I",
				List.of(new ColdValue.ConcreteInt(5, Provenance.EMPTY))
		);

		assertThat(result.truncatedByBudget()).isFalse();
		assertThat(result.returnValue()).isInstanceOf(ColdValue.ConcreteInt.class);
		int expected = SampleFixtures.arithmeticAndLoop(5);
		assertThat(((ColdValue.ConcreteInt) result.returnValue()).value()).isEqualTo(expected);
	}

	@Test
	void autoRunsClinitForStaticTable() throws IOException {
		ColdSpotVm vm = createVm();
		ExecutionResult result = vm.execute(
				internalName(SampleFixtures.class),
				"readStaticTable",
				"(I)I",
				List.of(new ColdValue.ConcreteInt(2, Provenance.EMPTY))
		);

		assertThat(result.truncatedByBudget()).isFalse();
		assertThat(result.returnValue()).isInstanceOf(ColdValue.ConcreteInt.class);
		assertThat(((ColdValue.ConcreteInt) result.returnValue()).value()).isEqualTo(30);
	}

	@Test
	void tracksInstanceFieldsAcrossCalls() throws IOException {
		ColdSpotVm vm = createVm();
		ExecutionResult result = vm.execute(
				internalName(SampleFixtures.class),
				"useInstanceFields",
				"(II)I",
				List.of(
						new ColdValue.ConcreteInt(10, Provenance.EMPTY),
						new ColdValue.ConcreteInt(7, Provenance.EMPTY)
				)
		);

		assertThat(result.truncatedByBudget()).isFalse();
		assertThat(result.returnValue()).isInstanceOf(ColdValue.ConcreteInt.class);
		assertThat(((ColdValue.ConcreteInt) result.returnValue()).value()).isEqualTo(34);
	}

	@Test
	void shimsStringAndStringBuilder() throws IOException {
		ColdSpotVm vm = createVm();
		var seedHeapResult = vm.execute(
				internalName(SampleFixtures.class),
				"stringAndBuilder",
				"(Ljava/lang/String;I)Ljava/lang/String;",
				List.of(
						// Use a constant-folded string by wrapping via a helper or testing unknown/concrete
						new ColdValue.UnknownValue(software.coley.coldspot.value.ValueKind.REFERENCE, "java/lang/String", Provenance.EMPTY),
						new ColdValue.ConcreteInt(42, Provenance.EMPTY)
				)
		);
		// With unknown prefix, StringBuilder becomes unknown and returns UnknownValue
		assertThat(seedHeapResult.returnValue()).isInstanceOf(ColdValue.UnknownValue.class);

		// Now test with a concrete String allocated via a helper method
		MapClassResolver resolver = new MapClassResolver()
				.addClass(SampleFixtures.class)
				.addClass(StringCallFixture.class);
		ColdSpotVm stringVm = new ColdSpotVm(resolver);
		ExecutionResult strResult = stringVm.execute(
				internalName(StringCallFixture.class),
				"buildGreeting",
				"()Ljava/lang/String;",
				List.of()
		);
		assertThat(strResult.truncatedByBudget()).isFalse();
		assertThat(strResult.returnValue()).isInstanceOf(ColdValue.ObjectRef.class);
		ColdValue.ObjectRef ref = (ColdValue.ObjectRef) strResult.returnValue();
		HeapObject obj = strResult.finalHeap().getObject(ref.heapId());
		assertThat(obj).isInstanceOf(HeapObject.HeapString.class);
		assertThat(((HeapObject.HeapString) obj).value()).isEqualTo("cold:42");
	}

	static class StringCallFixture {
		static String buildGreeting() {
			return SampleFixtures.stringAndBuilder("cold", 42);
		}
	}

	@Test
	void shimsSystemArrayCopy() throws IOException {
		ColdSpotVm vm = createVm();
		ExecutionResult result = vm.execute(
				internalName(SampleFixtures.class),
				"arrayCopySum",
				"()I",
				List.of()
		);

		assertThat(result.truncatedByBudget()).isFalse();
		assertThat(result.returnValue()).isInstanceOf(ColdValue.ConcreteInt.class);
		assertThat(((ColdValue.ConcreteInt) result.returnValue()).value()).isEqualTo(15);
	}

	@Test
	void truncatesInfiniteLoopByBudget() throws IOException {
		MapClassResolver resolver = new MapClassResolver().addClass(SampleFixtures.class);
		ColdSpotVm vm = new ColdSpotVm(resolver, new ColdConfig(500, 16, 32, true));
		ExecutionResult result = vm.execute(
				internalName(SampleFixtures.class),
				"infiniteLoop",
				"()I",
				List.of()
		);

		assertThat(result.truncatedByBudget()).isTrue();
		assertThat(result.stepsExecuted()).isLessThanOrEqualTo(500);
	}
}
