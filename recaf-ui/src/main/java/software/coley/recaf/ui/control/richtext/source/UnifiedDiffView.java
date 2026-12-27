package software.coley.recaf.ui.control.richtext.source;

import jakarta.annotation.Nonnull;
import javafx.geometry.Pos;
import javafx.scene.control.Label;
import javafx.scene.control.ScrollPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.VBox;
import javafx.scene.text.Text;
import javafx.scene.text.TextFlow;

/**
 * GitHub-style unified diff view with dual line numbers, {@code +}/{@code -} gutter markers,
 * and exact intra-line substring highlighting.
 */
public final class UnifiedDiffView extends ScrollPane {
	private final VBox rowsBox = new VBox();

	public UnifiedDiffView() {
		getStyleClass().add("unified-diff-view");
		setFitToWidth(true);
		setHbarPolicy(ScrollBarPolicy.AS_NEEDED);
		setVbarPolicy(ScrollBarPolicy.AS_NEEDED);
		rowsBox.getStyleClass().add("unified-diff-rows");
		setContent(rowsBox);
	}

	/** Populates the view with a unified diff between {@code oldText} and {@code newText}. */
	@Nonnull
	public UnifiedDiffUtil.DiffResult showDiff(@Nonnull String oldText, @Nonnull String newText) {
		UnifiedDiffUtil.DiffResult result = UnifiedDiffUtil.diff(oldText, newText);
		rowsBox.getChildren().clear();

		for (UnifiedDiffUtil.Row r : result.rows()) {
			HBox row = new HBox();
			row.setAlignment(Pos.CENTER_LEFT);
			row.getStyleClass().add("unified-diff-row");
			switch (r.kind()) {
				case ADD -> row.getStyleClass().add("unified-diff-add");
				case DELETE -> row.getStyleClass().add("unified-diff-del");
				default -> {}
			}

			Label oldNum = new Label(r.oldLine() == null ? "" : String.valueOf(r.oldLine()));
			oldNum.getStyleClass().add("unified-diff-num");
			Label newNum = new Label(r.newLine() == null ? "" : String.valueOf(r.newLine()));
			newNum.getStyleClass().add("unified-diff-num");
			Label sign = new Label(switch (r.kind()) {
				case ADD -> "+";
				case DELETE -> "-";
				case SAME -> " ";
			});
			sign.getStyleClass().addAll("unified-diff-sign", switch (r.kind()) {
				case ADD -> "sign-add";
				case DELETE -> "sign-del";
				case SAME -> "sign-same";
			});

			TextFlow content = new TextFlow();
			content.getStyleClass().add("unified-diff-text");
			HBox.setHgrow(content, Priority.ALWAYS);
			if (r.inline() != null) {
				Text pre = new Text(r.inline().prefix());
				pre.getStyleClass().add("diff-ctx");
				Text mid = new Text(r.inline().changed());
				mid.getStyleClass().add(r.kind() == UnifiedDiffUtil.Kind.ADD ? "diff-add-inline" : "diff-del-inline");
				Text suf = new Text(r.inline().suffix());
				suf.getStyleClass().add("diff-ctx");
				if (!r.inline().prefix().isEmpty()) content.getChildren().add(pre);
				if (!r.inline().changed().isEmpty()) content.getChildren().add(mid);
				if (!r.inline().suffix().isEmpty()) content.getChildren().add(suf);
			} else {
				Text body = new Text(r.text());
				body.getStyleClass().add(switch (r.kind()) {
					case ADD -> "diff-add-text";
					case DELETE -> "diff-del-text";
					case SAME -> "diff-ctx";
				});
				content.getChildren().add(body);
			}

			row.getChildren().addAll(oldNum, newNum, sign, content);
			rowsBox.getChildren().add(row);
		}
		return result;
	}
}
