package convex.db.calcite;

import org.apache.calcite.runtime.CalciteContextException;
import org.apache.calcite.runtime.CalciteResourceKey;
import org.apache.calcite.runtime.Resources;
import org.apache.calcite.sql.SqlUtil;
import org.apache.calcite.sql.parser.SqlParserPos;
import org.apache.calcite.sql.validate.SqlValidatorException;

/**
 * Structured SQLSTATE classification for Calcite validation and DDL errors.
 *
 * <p>Classifies errors directly from Calcite's typed {@code CalciteResource}
 * method names rather than parsing formatted English error strings, so
 * classification is locale-independent and unaffected by message wording.</p>
 */
public final class ConvexSqlValidation {
	private ConvexSqlValidation() {}

	/**
	 * Maps a Calcite resource element to a specific PostgreSQL/SQL standard
	 * SQLSTATE code when known, or {@code null} to fall back to generic
	 * validation classification ({@code 42000}).
	 */
	public static String sqlStateForResource(Resources.Element resource) {
		String name = CalciteResourceKey.methodName(resource);
		if (name == null) return null;
		return switch (name) {
			case "columnNotNullable" -> "23000";
			case "objectNotFound",
				 "objectNotFoundDidYouMean",
				 "objectNotFoundWithin",
				 "objectNotFoundWithinDidYouMean",
				 "tableNameNotFound",
				 "tableNameNotFoundDidYouMean" -> "42P01";
			case "columnNotFound",
				 "columnNotFoundDidYouMean",
				 "columnNotFoundInTable",
				 "columnNotFoundInTableDidYouMean",
				 "unknownTargetColumn",
				 "unknownField",
				 "unknownRowField",
				 "selectStarExcludeListContainsUnknownColumns",
				 "selectStarReplaceListContainsUnknownColumns" -> "42703";
			default -> null;
		};
	}

	/**
	 * Attaches a structured SQLSTATE to a {@link CalciteContextException} when
	 * its source resource maps to a specific SQLSTATE, otherwise returns the
	 * exception unchanged.
	 */
	public static CalciteContextException classify(CalciteContextException ex, Resources.Element resource) {
		String sqlState = sqlStateForResource(resource);
		return (sqlState == null) ? ex : new ClassifiedValidationException(ex, sqlState);
	}

	/**
	 * Builds a {@link CalciteContextException} at {@code pos} for {@code resource},
	 * attaching its structured SQLSTATE when known.
	 */
	public static CalciteContextException newContextException(
			SqlParserPos pos, Resources.ExInst<SqlValidatorException> resource) {
		return classify(SqlUtil.newContextException(pos, resource), resource);
	}

	/**
	 * A {@link CalciteContextException} carrying a structured SQLSTATE while
	 * preserving Calcite's original exception hierarchy, source position, cause,
	 * and formatted message.
	 */
	public static final class ClassifiedValidationException extends CalciteContextException {
		private static final long serialVersionUID = 1L;
		private final String sqlState;
		private final String formattedMessage;

		ClassifiedValidationException(CalciteContextException delegate, String sqlState) {
			super(delegate.getMessage(), delegate.getCause(),
					delegate.getPosLine(), delegate.getPosColumn(),
					delegate.getEndPosLine(), delegate.getEndPosColumn());
			if (delegate.getOriginalStatement() != null) {
				setOriginalStatement(delegate.getOriginalStatement());
			}
			this.sqlState = sqlState;
			this.formattedMessage = delegate.getMessage();
		}

		public String getSQLState() {
			return sqlState;
		}

		@Override
		public String getMessage() {
			return formattedMessage;
		}
	}
}
