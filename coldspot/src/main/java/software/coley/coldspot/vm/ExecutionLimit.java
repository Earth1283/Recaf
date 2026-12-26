package software.coley.coldspot.vm;

/** Internal non-local exit for a resource limit or an invalid bytecode state. */
final class ExecutionLimit extends RuntimeException {
	static final ExecutionLimit INSTANCE = new ExecutionLimit();

	private ExecutionLimit() {
		super(null, null, false, false);
	}
}
