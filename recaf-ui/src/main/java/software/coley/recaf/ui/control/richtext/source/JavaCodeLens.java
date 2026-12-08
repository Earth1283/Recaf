package software.coley.recaf.ui.control.richtext.source;

import jakarta.annotation.Nonnull;
import jakarta.annotation.Nullable;
import software.coley.recaf.info.ClassInfo;
import software.coley.recaf.info.member.ClassMember;
import software.coley.recaf.info.member.FieldMember;
import software.coley.recaf.info.member.MethodMember;
import software.coley.recaf.path.ClassMemberPathNode;
import software.coley.recaf.path.ClassPathNode;
import software.coley.recaf.path.PathNode;
import software.coley.recaf.services.comment.ClassComments;
import software.coley.recaf.services.comment.CommentManager;
import software.coley.recaf.services.comment.WorkspaceComments;
import software.coley.recaf.services.navigation.Actions;
import software.coley.recaf.services.search.SearchFeedback;
import software.coley.recaf.services.search.SearchService;
import software.coley.recaf.services.search.match.StringPredicate;
import software.coley.recaf.services.search.query.ReferenceQuery;
import software.coley.recaf.services.search.result.ClassReferenceResult;
import software.coley.recaf.services.search.result.MemberReference;
import software.coley.recaf.services.search.result.MemberReferenceResult;
import software.coley.recaf.services.search.result.Result;
import software.coley.recaf.services.source.AstResolveResult;
import software.coley.recaf.services.source.ResolverAdapter;
import software.coley.recaf.ui.control.richtext.codelens.CodeLensItem;
import software.coley.recaf.workspace.model.Workspace;
import software.coley.sourcesolver.model.ClassModel;
import software.coley.sourcesolver.model.CompilationUnitModel;
import software.coley.sourcesolver.model.MethodModel;
import software.coley.sourcesolver.model.TypeModel;
import software.coley.sourcesolver.model.VariableModel;
import software.coley.sourcesolver.util.Range;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BooleanSupplier;

/**
 * Collects {@link CodeLensItem} headers (reference counts and saved comments) for declarations in a {@link CompilationUnitModel}.
 */
public final class JavaCodeLens {
	private static final int MAX_COMMENT_PREVIEW_LENGTH = 72;

	private JavaCodeLens() {}

	/**
	 * Collect CodeLens headers for all class, method, and field declarations in the given compilation unit.
	 *
	 * @param unit
	 * 		Parsed AST compilation unit.
	 * @param resolver
	 * 		AST resolver for mapping declarations to workspace paths.
	 * @param workspace
	 * 		Current workspace.
	 * @param commentManager
	 * 		Comment manager for reading class/member notes.
	 * @param searchService
	 * 		Search service for counting workspace references.
	 * @param actions
	 * 		Navigation actions for click handlers.
	 * @param showReferences
	 * 		Whether to include reference count headers.
	 * @param showComments
	 * 		Whether to include comment headers.
	 * @param cancelled
	 * 		Cancellation check for aborting workspace reference scans early.
	 *
	 * @return Collected CodeLens items.
	 */
	@Nonnull
	public static List<CodeLensItem> collect(@Nonnull CompilationUnitModel unit,
	                                         @Nonnull ResolverAdapter resolver,
	                                         @Nonnull Workspace workspace,
	                                         @Nonnull CommentManager commentManager,
	                                         @Nonnull SearchService searchService,
	                                         @Nullable Actions actions,
	                                         boolean showReferences,
	                                         boolean showComments,
	                                         @Nonnull BooleanSupplier cancelled) {
		if (!showReferences && !showComments)
			return List.of();

		String source = unit.getInputSource();
		JavaInlayHints.LineIndex lineIndex = JavaInlayHints.LineIndex.of(source);

		List<DeclarationTarget> targets = new ArrayList<>();
		Set<String> declaredClassNames = new HashSet<>();

		for (ClassModel classModel : unit.getRecursiveChildrenOfType(ClassModel.class)) {
			if (cancelled.getAsBoolean())
				return List.of();

			AstResolveResult resolvedClass = resolver.adapt(classModel.resolve(resolver), classModel);
			ClassPathNode classPath = resolvedClass == null ? null : resolvedClass.path().getPathOfType(ClassInfo.class);
			if (classPath == null)
				continue;

			String className = classPath.getValue().getName();
			declaredClassNames.add(className);

			int classOffset = classDeclarationOffset(classModel);
			if (classOffset >= 0) {
				int line = lineIndex.lineOf(classOffset);
				int indent = computeLineIndent(source, lineIndex, line);
				targets.add(new DeclarationTarget(line, indent, classPath, className, null));
			}

			for (MethodModel methodModel : classModel.getMethods()) {
				AstResolveResult resolvedMethod = resolver.adapt(methodModel.resolve(resolver), methodModel);
				ClassMemberPathNode memberPath = resolvedMethod != null && resolvedMethod.path() instanceof ClassMemberPathNode cmp ? cmp : null;
				if (memberPath == null)
					continue;
				int methodOffset = methodDeclarationOffset(methodModel);
				if (methodOffset >= 0) {
					int line = lineIndex.lineOf(methodOffset);
					int indent = computeLineIndent(source, lineIndex, line);
					targets.add(new DeclarationTarget(line, indent, memberPath, className, memberPath.getValue()));
				}
			}

			for (VariableModel fieldModel : classModel.getFields()) {
				AstResolveResult resolvedField = resolver.adapt(fieldModel.resolve(resolver), fieldModel);
				ClassMemberPathNode memberPath = resolvedField != null && resolvedField.path() instanceof ClassMemberPathNode cmp ? cmp : null;
				if (memberPath == null)
					continue;
				int fieldOffset = fieldDeclarationOffset(fieldModel);
				if (fieldOffset >= 0) {
					int line = lineIndex.lineOf(fieldOffset);
					int indent = computeLineIndent(source, lineIndex, line);
					targets.add(new DeclarationTarget(line, indent, memberPath, className, memberPath.getValue()));
				}
			}
		}

		if (targets.isEmpty() || cancelled.getAsBoolean())
			return List.of();

		Map<String, Integer> classRefCounts = new HashMap<>();
		Map<MemberReference, Integer> memberRefCounts = new HashMap<>();
		if (showReferences && !declaredClassNames.isEmpty()) {
			countReferences(workspace, searchService, declaredClassNames, classRefCounts, memberRefCounts, cancelled);
			if (cancelled.getAsBoolean())
				return List.of();
		}

		WorkspaceComments workspaceComments = showComments ? commentManager.getWorkspaceComments(workspace) : null;
		List<CodeLensItem> items = new ArrayList<>();

		for (DeclarationTarget target : targets) {
			if (showReferences) {
				if (target.member() == null) {
					int count = classRefCounts.getOrDefault(target.className(), 0);
					String label = formatReferenceCount(count);
					items.add(new CodeLensItem(target.line(), target.indent(), CodeLensItem.Kind.REFERENCE, label,
							actions == null ? null : () -> actions.findClassUsages(target.className())));
				} else {
					MemberReference key = new MemberReference(target.className(), target.member().getName(), target.member().getDescriptor());
					int count = memberRefCounts.getOrDefault(key, 0);
					String label = formatReferenceCount(count);
					items.add(new CodeLensItem(target.line(), target.indent(), CodeLensItem.Kind.REFERENCE, label,
							actions == null ? null : () -> actions.findMemberUsages(key.owner(), key.name(), key.desc())));
				}
			}

			if (showComments && workspaceComments != null) {
				ClassPathNode classPath = target.path().getPathOfType(ClassInfo.class);
				ClassComments classComments = classPath == null ? null : workspaceComments.getClassComments(classPath);
				if (classComments != null) {
					String rawComment = switch (target.member()) {
						case null -> classComments.getClassComment();
						case MethodMember mm -> classComments.getMethodComment(mm);
						case FieldMember fm -> classComments.getFieldComment(fm);
						default -> null;
					};
					String preview = formatCommentPreview(rawComment);
					if (preview != null) {
						items.add(new CodeLensItem(target.line(), target.indent(), CodeLensItem.Kind.COMMENT, preview,
								actions == null ? null : () -> actions.openCommentEditing(target.path())));
					}
				}
			}
		}

		return items;
	}

	private static void countReferences(@Nonnull Workspace workspace,
	                                    @Nonnull SearchService searchService,
	                                    @Nonnull Set<String> targetClasses,
	                                    @Nonnull Map<String, Integer> classCounts,
	                                    @Nonnull Map<MemberReference, Integer> memberCounts,
	                                    @Nonnull BooleanSupplier cancelled) {
		StringPredicate ownerPredicate = new StringPredicate("codelens-owners", targetClasses::contains);
		SearchFeedback feedback = new SearchFeedback() {
			@Override
			public boolean hasRequestedCancellation() {
				return cancelled.getAsBoolean() || super.hasRequestedCancellation();
			}

			@Override
			public boolean doAcceptResult(@Nonnull Result<?> result) {
				if (result instanceof ClassReferenceResult classRef) {
					String name = classRef.getValue().name();
					classCounts.merge(name, 1, Integer::sum);
				} else if (result instanceof MemberReferenceResult memberRef) {
					MemberReference ref = memberRef.getValue();
					memberCounts.merge(ref, 1, Integer::sum);
				}
				return false; // Counted inline; avoid retaining full result objects.
			}
		};
		searchService.search(workspace, List.of(
				new ReferenceQuery(ownerPredicate, true),
				new ReferenceQuery(ownerPredicate, null, null)
		), feedback);
	}

	@Nonnull
	static String formatReferenceCount(int count) {
		return count == 1 ? "1 reference" : count + " references";
	}

	@Nullable
	static String formatCommentPreview(@Nullable String rawComment) {
		if (rawComment == null || rawComment.isBlank())
			return null;
		String firstLine = null;
		for (String line : rawComment.split("\\R")) {
			String trimmed = line.trim();
			if (!trimmed.isEmpty()) {
				firstLine = trimmed;
				break;
			}
		}
		if (firstLine == null)
			return null;
		if (firstLine.length() > MAX_COMMENT_PREVIEW_LENGTH)
			firstLine = firstLine.substring(0, MAX_COMMENT_PREVIEW_LENGTH - 3) + "...";
		return "// " + firstLine;
	}

	private static int classDeclarationOffset(@Nonnull ClassModel model) {
		Range modRange = model.getModifiers().getRange();
		if (!modRange.isUnknown())
			return modRange.begin();
		return model.getRange().isUnknown() ? -1 : model.getRange().begin();
	}

	private static int methodDeclarationOffset(@Nonnull MethodModel model) {
		Range retRange = model.getReturnType().getRange();
		if (!retRange.isUnknown())
			return retRange.begin();
		Range modRange = model.getModifiers().getRange();
		if (!modRange.isUnknown())
			return modRange.begin();
		return model.getRange().isUnknown() ? -1 : model.getRange().begin();
	}

	private static int fieldDeclarationOffset(@Nonnull VariableModel model) {
		TypeModel type = model.getType();
		if (type != null && !type.getRange().isUnknown())
			return type.getRange().begin();
		Range modRange = model.getModifiers().getRange();
		if (!modRange.isUnknown())
			return modRange.begin();
		return model.getRange().isUnknown() ? -1 : model.getRange().begin();
	}

	private static int computeLineIndent(@Nonnull String source, @Nonnull JavaInlayHints.LineIndex lineIndex, int line) {
		int idx = lineIndex.lineOf(0); // dummy; find line start by scanning from offset
		// Find start of 1-indexed line
		int currentLine = 1;
		int pos = 0;
		while (currentLine < line && pos < source.length()) {
			if (source.charAt(pos) == '\n')
				currentLine++;
			pos++;
		}
		int indent = 0;
		while (pos + indent < source.length()) {
			char c = source.charAt(pos + indent);
			if (c == ' ' || c == '\t')
				indent++;
			else
				break;
		}
		return indent;
	}

	private record DeclarationTarget(int line, int indent, @Nonnull PathNode<?> path,
	                                 @Nonnull String className, @Nullable ClassMember member) {}
}
