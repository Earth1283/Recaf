package software.coley.recaf.services.deobfuscation;

import org.junit.jupiter.api.Test;
import software.coley.recaf.services.deobfuscation.transform.generic.ColdSpotSimplificationTransformer;
import software.coley.recaf.services.transform.BuiltinTransformationPresets;
import software.coley.recaf.services.transform.JvmClassTransformer;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.objectweb.asm.Opcodes.*;

class ColdSpotSimplificationTransformerTest extends TransformerTestBase {
	private static final List<Class<? extends JvmClassTransformer>> PLAN = List.of(ColdSpotSimplificationTransformer.class);

	@Test
	void coldSpotPresetRemovesDeadStoresButPreservesThrowingExpressions() {
		var preset = BuiltinTransformationPresets.COLDSPOT;
		assertEquals(1, preset.maxPasses());
		assertEquals(1, preset.transformers().size());
		assertEquals(ColdSpotSimplificationTransformer.class.getName(), preset.transformers().getFirst().transformerClassName());
		validateAfterAssembly("""
				.method public static example (I)I {
				    parameters: { x },
				    code: {
				        sipush 1234
				        istore unused
				        bipush 42
				        iload x
				        idiv
				        istore ignored
				        iconst_1
				        ireturn
				    }
				}
				""", PLAN, asm -> {
			assertFalse(asm.contains("1234"));
			assertFalse(asm.contains("istore"));
			assertTrue(asm.contains("idiv"));
			assertTrue(asm.contains("pop"));
		});
	}

	@Test
	void eliminatesInterproceduralOpaquePredicate() {
		validateBeforeAfterDecompile("""
				.method private static opaqueZero (I)I {
				    parameters: { x },
				    code: {
				        iload x
				        iconst_2
				        imul
				        iconst_1
				        iand
				        ireturn
				    }
				}
				.method public static choose (I)I {
				    parameters: { input },
				    code: {
				        iload input
				        invokestatic Example.opaqueZero (I)I
				        ifeq Live
				        sipush 999
				        ireturn
				    Live:
				        bipush 42
				        ireturn
				    }
				}
				""", PLAN, "999", "return 42;");
	}

	@Test
	void foldsInterproceduralStringDecryptor() {
		validateBeforeAfterDecompile("""
				.method private static xorDecrypt (Ljava/lang/String;I)Ljava/lang/String; {
				    parameters: { s, key },
				    code: {
				        iload key
				        pop
				        aload s
				        invokevirtual java/lang/String.toUpperCase ()Ljava/lang/String;
				        areturn
				    }
				}
				.method public static getSecret ()Ljava/lang/String; {
				    code: {
				        ldc "coldspot"
				        bipush 7
				        invokestatic Example.xorDecrypt (Ljava/lang/String;I)Ljava/lang/String;
				        areturn
				    }
				}
				""", PLAN, "xorDecrypt(", "\"COLDSPOT\"");
	}

	@Test
	void collapsesSingleTargetSwitchAfterPathRefinement() {
		validateAfterAssembly("""
				.method public static example (I)I {
				    parameters: { x },
				    code: {
				        iload x
				        iconst_4
				        imul
				        iconst_3
				        iand
				        lookupswitch {
				            0: CaseZero,
				            1: CaseOne,
				            default: CaseDefault
				        }
				    CaseZero:
				        bipush 77
				        ireturn
				    CaseOne:
				        bipush 11
				        ireturn
				    CaseDefault:
				        bipush 22
				        ireturn
				    }
				}
				""", PLAN, asm -> {
			assertFalse(asm.contains("lookupswitch"));
			assertFalse(asm.contains("bipush 11"));
			assertFalse(asm.contains("bipush 22"));
			assertTrue(asm.contains("bipush 77"));
		});
	}

	@Test
	void refusesToFoldImpureStaticFieldMutation() {
		validateNoTransformation("""
				.field private static counter I
				.method private static bump ()I {
				    code: {
				        getstatic Example.counter I
				        iconst_1
				        iadd
				        putstatic Example.counter I
				        bipush 42
				        ireturn
				    }
				}
				.method public static caller ()I {
				    code: {
				        invokestatic Example.bump ()I
				        ireturn
				    }
				}
				""", PLAN);
	}

	@Test
	void specializesPrivateHelperViaIpcpAndEliminatesDeadBranch() {
		validateBeforeAfterDecompile("""
				.method private static helper (I)I {
				    parameters: { mode },
				    code: {
				        iload mode
				        iconst_1
				        if_icmpeq Live
				        sipush 999
				        ireturn
				    Live:
				        bipush 42
				        ireturn
				    }
				}
				.method public static entry ()I {
				    code: {
				        iconst_1
				        invokestatic Example.helper (I)I
				        ireturn
				    }
				}
				""", PLAN, "999", "return 42;");
	}

	@Test
	void squashesEffectivelyFinalClinitStaticField() {
		validateBeforeAfterDecompile("""
				.field private static computed I
				.method static <clinit> ()V {
				    code: {
				        bipush 20
				        bipush 22
				        iadd
				        putstatic Example.computed I
				        return
				    }
				}
				.method public static readComputed ()I {
				    code: {
				        getstatic Example.computed I
				        ireturn
				    }
				}
				""", PLAN, "return computed;", "return 42;");
	}

	@Test
	void cascadesStaticFieldAndChainedHelperFolding() {
		validateBeforeAfterDecompile("""
				.field private static seed I
				.method static <clinit> ()V {
				    code: {
				        bipush 10
				        putstatic Example.seed I
				        return
				    }
				}
				.method private static hop3 (I)I {
				    parameters: { z },
				    code: {
				        iload z
				        bipush 30
				        if_icmpeq Ok3
				        sipush 903
				        ireturn
				    Ok3:
				        iload z
				        bipush 12
				        iadd
				        ireturn
				    }
				}
				.method private static hop2 (I)I {
				    parameters: { y },
				    code: {
				        iload y
				        bipush 15
				        if_icmpeq Ok2
				        sipush 902
				        ireturn
				    Ok2:
				        iload y
				        iconst_2
				        imul
				        invokestatic Example.hop3 (I)I
				        ireturn
				    }
				}
				.method private static hop1 (I)I {
				    parameters: { x },
				    code: {
				        iload x
				        iconst_5
				        iadd
				        invokestatic Example.hop2 (I)I
				        ireturn
				    }
				}
				.method public static entry ()I {
				    code: {
				        getstatic Example.seed I
				        invokestatic Example.hop1 (I)I
				        ireturn
				    }
				}
				""", PLAN, "903", "return 42;");
	}
}
