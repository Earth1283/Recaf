package software.coley.coldspot;

import org.junit.jupiter.api.Test;
import org.objectweb.asm.Type;
import software.coley.coldspot.analysis.InterproceduralSlicer;
import software.coley.coldspot.value.ColdValue;
import software.coley.coldspot.value.InstructionSite;
import software.coley.coldspot.value.Provenance;
import software.coley.coldspot.vm.ColdSpotVm;
import software.coley.coldspot.vm.ExecutionResult;
import software.coley.coldspot.vm.MapClassResolver;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

class InterproceduralSlicingTest {

	static class SlicingFixture {
		static int computeValue(int x) {
			int shifted = x << 2;
			return shifted + 7;
		}

		static int unrelatedWork(int y) {
			int temp = y * 31;
			return temp ^ 0x55;
		}

		static int entry(int x, int y) {
			int needed = computeValue(x);
			int ignored = unrelatedWork(y);
			if (ignored == -999999) {
				return 0;
			}
			return needed + 1;
		}
	}

	@Test
	void slicesOnlyContributingMethods() throws IOException {
		MapClassResolver resolver = new MapClassResolver().addClass(SlicingFixture.class);
		ColdSpotVm vm = new ColdSpotVm(resolver);

		ExecutionResult result = vm.execute(
				Type.getInternalName(SlicingFixture.class),
				"entry",
				"(II)I",
				List.of(
						new ColdValue.ConcreteInt(10, Provenance.EMPTY),
						new ColdValue.ConcreteInt(3, Provenance.EMPTY)
				)
		);

		assertThat(result.returnValue()).isInstanceOf(ColdValue.ConcreteInt.class);
		assertThat(((ColdValue.ConcreteInt) result.returnValue()).value()).isEqualTo(48);

		Set<InstructionSite> slice = InterproceduralSlicer.sliceReturnValue(result);
		Map<String, Set<Integer>> byMethod = InterproceduralSlicer.groupByMethod(slice);

		String owner = Type.getInternalName(SlicingFixture.class);
		assertThat(byMethod).containsKey(owner + ".entry(II)I");
		assertThat(byMethod).containsKey(owner + ".computeValue(I)I");
		assertThat(byMethod).doesNotContainKey(owner + ".unrelatedWork(I)I");
	}
}
