package software.coley.coldspot;

import org.junit.jupiter.api.Test;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodNode;
import software.coley.coldspot.value.ColdValue;
import software.coley.coldspot.value.IntDomain;
import software.coley.coldspot.value.LongDomain;
import software.coley.coldspot.value.Provenance;
import software.coley.coldspot.vm.ColdSpotVm;
import software.coley.coldspot.vm.ExecutionResult;
import software.coley.coldspot.vm.MapClassResolver;

import java.io.IOException;

import static org.assertj.core.api.Assertions.assertThat;

class AbstractDomainTest {

	static class DomainFixture {
		static int mulTwoAndOne(int x) {
			return (x * 2) & 1;
		}

		static int shlTwoPlusOneAndOne(int x) {
			return ((x << 2) + 1) & 1;
		}

		static int orOneIsZero(int x) {
			return (x | 1) == 0 ? 999 : 42;
		}

		static int maskedRangeCheck(int x) {
			int m = x & 0xFF;
			if (m >= 0 && m < 256) {
				return 1;
			}
			return -1;
		}

		static long longMulTwoAndOne(long l) {
			return (l * 2L) & 1L;
		}

		static int longOrOneIsZero(long l) {
			return (l | 1L) == 0L ? 999 : 77;
		}
	}

	@Test
	void intDomainJoinPreservesKnownBitsAndInterval() {
		ColdValue joined = ColdValue.join(
				new ColdValue.ConcreteInt(2, Provenance.EMPTY),
				new ColdValue.ConcreteInt(4, Provenance.EMPTY)
		);
		assertThat(joined).isInstanceOf(ColdValue.AbstractInt.class);
		IntDomain domain = ((ColdValue.AbstractInt) joined).domain();
		assertThat(domain.min()).isEqualTo(2);
		assertThat(domain.max()).isEqualTo(4);
		assertThat(domain.knownZeros() & 1).isEqualTo(1);
	}

	@Test
	void longDomainCracksEvenAndOrOnePredicates() {
		LongDomain even = LongDomain.TOP.mul(LongDomain.constant(2L));
		assertThat(even.and(LongDomain.constant(1L)).asConstant()).isEqualTo(0L);

		LongDomain odd = LongDomain.TOP.or(LongDomain.constant(1L));
		assertThat((odd.knownOnes() & 1L)).isEqualTo(1L);
	}

	@Test
	void vmProvesOpaquePredicatesEndToEnd() throws IOException {
		MapClassResolver resolver = new MapClassResolver().addClass(DomainFixture.class);
		ClassNode cn = resolver.resolve(Type.getInternalName(DomainFixture.class));
		assertThat(cn).isNotNull();
		ColdSpotVm vm = new ColdSpotVm(resolver);

		ExecutionResult r1 = vm.analyzeMethod(cn, findMethod(cn, "mulTwoAndOne", "(I)I"));
		assertThat(r1.returnValue()).isInstanceOf(ColdValue.ConcreteInt.class);
		assertThat(((ColdValue.ConcreteInt) r1.returnValue()).value()).isEqualTo(0);

		ExecutionResult r2 = vm.analyzeMethod(cn, findMethod(cn, "shlTwoPlusOneAndOne", "(I)I"));
		assertThat(r2.returnValue()).isInstanceOf(ColdValue.ConcreteInt.class);
		assertThat(((ColdValue.ConcreteInt) r2.returnValue()).value()).isEqualTo(1);

		ExecutionResult r3 = vm.analyzeMethod(cn, findMethod(cn, "orOneIsZero", "(I)I"));
		assertThat(r3.returnValue()).isInstanceOf(ColdValue.ConcreteInt.class);
		assertThat(((ColdValue.ConcreteInt) r3.returnValue()).value()).isEqualTo(42);

		ExecutionResult r4 = vm.analyzeMethod(cn, findMethod(cn, "maskedRangeCheck", "(I)I"));
		assertThat(r4.returnValue()).isInstanceOf(ColdValue.ConcreteInt.class);
		assertThat(((ColdValue.ConcreteInt) r4.returnValue()).value()).isEqualTo(1);

		ExecutionResult r5 = vm.analyzeMethod(cn, findMethod(cn, "longMulTwoAndOne", "(J)J"));
		assertThat(r5.returnValue()).isInstanceOf(ColdValue.ConcreteLong.class);
		assertThat(((ColdValue.ConcreteLong) r5.returnValue()).value()).isEqualTo(0L);

		ExecutionResult r6 = vm.analyzeMethod(cn, findMethod(cn, "longOrOneIsZero", "(J)I"));
		assertThat(r6.returnValue()).isInstanceOf(ColdValue.ConcreteInt.class);
		assertThat(((ColdValue.ConcreteInt) r6.returnValue()).value()).isEqualTo(77);
	}

	private static MethodNode findMethod(ClassNode cn, String name, String desc) {
		return cn.methods.stream()
				.filter(m -> m.name.equals(name) && m.desc.equals(desc))
				.findFirst()
				.orElseThrow();
	}
}
