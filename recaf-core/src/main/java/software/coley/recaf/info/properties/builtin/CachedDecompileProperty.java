package software.coley.recaf.info.properties.builtin;

import jakarta.annotation.Nonnull;
import jakarta.annotation.Nullable;
import software.coley.recaf.info.ClassInfo;
import software.coley.recaf.info.properties.BasicProperty;
import software.coley.recaf.services.decompile.DecompileResult;
import software.coley.recaf.services.decompile.Decompiler;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Built in property to cache decompilation results for {@link software.coley.recaf.info.ClassInfo} instances,
 * reducing wasted duplicate work on decompiling the same code over and over again.
 *
 * @author Matt Coley
 */
public class CachedDecompileProperty extends BasicProperty<CachedDecompileProperty.Cache> {
	public static final String KEY = "cached-decompiled-code";

	/**
	 * New empty cache.
	 */
	public CachedDecompileProperty() {
		super(KEY, new Cache());
	}

	/**
	 * @param classInfo
	 * 		Class to cache decompilation of.
	 * @param decompiler
	 * 		Associated  decompiler.
	 * @param result
	 * 		Decompiler result to cache.
	 */
	public static void set(@Nonnull ClassInfo classInfo, @Nonnull Decompiler decompiler,
						   @Nonnull DecompileResult result) {
		set(classInfo, decompiler, result, false);
	}

	/**
	 * Stores a decompilation in the selected source view's cache.
	 *
	 * @param classInfo Class to cache.
	 * @param decompiler Associated decompiler.
	 * @param result Decompiler result.
	 * @param simplified Whether this was requested for the simplified flow view.
	 */
	public static void set(@Nonnull ClassInfo classInfo, @Nonnull Decompiler decompiler,
	                       @Nonnull DecompileResult result, boolean simplified) {
		synchronized (classInfo) {
			Cache cache = classInfo.getPropertyValueOrNull(KEY);
			if (cache == null) {
				CachedDecompileProperty property = new CachedDecompileProperty();
				classInfo.setProperty(property);
				cache = property.value();
			}
			cache.results.put(new CacheKey(decompiler.getName(), simplified), result);
		}
	}

	/**
	 * @param classInfo
	 * 		Class with cached decompilation.
	 * @param decompiler
	 * 		Associated decompiler.
	 *
	 * @return Cached decompilation result, or {@code null} when no cached value exists.
	 */
	@Nullable
	public static DecompileResult get(@Nonnull ClassInfo classInfo, @Nonnull Decompiler decompiler) {
		return get(classInfo, decompiler, false);
	}

	/**
	 * Reads the cached decompilation for a particular source view.
	 *
	 * @param classInfo Class to look up.
	 * @param decompiler Associated decompiler.
	 * @param simplified Whether this was requested for the simplified flow view.
	 * @return Cached result, if present.
	 */
	@Nullable
	public static DecompileResult get(@Nonnull ClassInfo classInfo, @Nonnull Decompiler decompiler, boolean simplified) {
		synchronized (classInfo) {
			Cache cache = classInfo.getPropertyValueOrNull(KEY);
			return cache == null ? null : cache.results.get(new CacheKey(decompiler.getName(), simplified));
		}
	}

	/**
	 * @param info
	 * 		Info instance.
	 */
	public static void remove(@Nonnull ClassInfo info) {
		synchronized (info) {
			info.removeProperty(KEY);
		}
	}

	@Override
	public boolean persistent() {
		// We should disregard decompilation results between 'versions' of an info object.
		return false;
	}

	/**
	 * Basic cache for decompiler results.
	 */
	public static class Cache {
		private final Map<CacheKey, DecompileResult> results = new ConcurrentHashMap<>();

		/**
		 * @param decompilerId
		 * 		Unique ID of decompiler.
		 *
		 * @return Decompiler result of prior run.
		 */
		public DecompileResult get(String decompilerId) {
			return results.get(new CacheKey(decompilerId, false));
		}

		/**
		 * @param decompilerId
		 * 		Unique ID of decompiler.
		 * @param result
		 * 		Decompiler result to cache.
		 */
		public void save(String decompilerId, DecompileResult result) {
			results.put(new CacheKey(decompilerId, false), result);
		}
	}

	private record CacheKey(String decompilerId, boolean simplified) {}
}
