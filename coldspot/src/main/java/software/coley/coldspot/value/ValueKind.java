package software.coley.coldspot.value;

import jakarta.annotation.Nonnull;
import org.objectweb.asm.Type;

/**
 * JVM computational value categories used by the ColdSpot abstract lattice.
 */
public enum ValueKind {
	INT(1),
	LONG(2),
	FLOAT(1),
	DOUBLE(2),
	REFERENCE(1),
	RETURN_ADDRESS(1);

	private final int category;

	ValueKind(int category) {
		this.category = category;
	}

	/**
	 * @return JVM operand-stack category ({@code 2} for {@code long}/{@code double}, {@code 1} otherwise).
	 */
	public int category() {
		return category;
	}

	/**
	 * Maps an ASM {@link Type} to its computational {@link ValueKind}.
	 *
	 * @param type
	 * 		ASM type descriptor.
	 *
	 * @return Corresponding value kind.
	 */
	@Nonnull
	public static ValueKind fromAsmType(@Nonnull Type type) {
		return switch (type.getSort()) {
			case Type.BOOLEAN, Type.CHAR, Type.BYTE, Type.SHORT, Type.INT -> INT;
			case Type.LONG -> LONG;
			case Type.FLOAT -> FLOAT;
			case Type.DOUBLE -> DOUBLE;
			case Type.ARRAY, Type.OBJECT -> REFERENCE;
			default -> throw new IllegalArgumentException("Unsupported ASM type sort: " + type);
		};
	}
}
