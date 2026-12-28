package convex.core.lang.reader;

import org.antlr.v4.runtime.BaseErrorListener;
import org.antlr.v4.runtime.NoViableAltException;
import org.antlr.v4.runtime.RecognitionException;
import org.antlr.v4.runtime.Recognizer;
import org.antlr.v4.runtime.Token;
import convex.core.lang.reader.antlr.ConvexParser;
import org.antlr.v4.runtime.ParserRuleContext;
import org.antlr.v4.runtime.Parser;

import convex.core.exceptions.ParseException;

public class ConvexErrorListener extends BaseErrorListener {

	@Override
	public void syntaxError(Recognizer<?, ?> recognizer, Object offendingSymbol, int line, int charPositionInLine,
			String msg, RecognitionException e) {
		Token startToken=(e instanceof NoViableAltException nvae)?nvae.getStartToken():null;
		if (!isOpenBracket(startToken)) {
			Token open=outermostOpenBracket(recognizer);
			if (open!=null) startToken=open;
		}
		if (startToken!=null) {
			String startText=startToken.getText();
			boolean isUnclosed=isOpenBracket(startToken);
			if (isUnclosed) {
				String openPos=startToken.getLine()+":"+startToken.getCharPositionInLine();
				if (offendingSymbol instanceof Token tok && "<EOF>".equals(tok.getText())) {
					msg="unexpected end of input (unclosed '"+startText+"' at "+openPos+")";
				} else if (offendingSymbol instanceof Token tok) {
					String closePos=tok.getLine()+":"+tok.getCharPositionInLine();
					msg="'"+startText+"' at "+openPos+" closed by mismatched '"+tok.getText()+"' at "+closePos;
				} else {
					msg="unmatched '"+startText+"' at "+openPos;
				}
			} else if (!(e instanceof NoViableAltException)) {
				msg=describeToken(offendingSymbol,msg);
			}
		} else {
			msg=describeToken(offendingSymbol,msg);
		}
		throw new ParseException("Parse error at "+line+":"+charPositionInLine+": "+msg,e);
	}

	/**
	 * Gets the opening bracket of the outermost data structure being read when
	 * an error is found, or null if the error is not inside one.
	 */
	private static Token outermostOpenBracket(Recognizer<?, ?> recognizer) {
		if (!(recognizer instanceof Parser parser)) return null;
		Token result=null;
		for (ParserRuleContext ctx=parser.getContext(); ctx!=null; ctx=ctx.getParent()) {
			if (ctx instanceof ConvexParser.DataStructureContext) result=ctx.getStart();
		}
		return result;
	}

	private static boolean isOpenBracket(Token token) {
		if (token==null) return false;
		String text=token.getText();
		return "(".equals(text)||"[".equals(text)||"{".equals(text);
	}

	private static String describeToken(Object offendingSymbol, String msg) {
		if (offendingSymbol instanceof Token tok) {
			// Parser error: produce human-readable messages instead of ANTLR jargon
			String text=AntlrReader.truncate(tok.getText());
			if ("<EOF>".equals(text)) {
				msg="empty input (expected a form)";
			} else if (")".equals(text)||"]".equals(text)||"}".equals(text)) {
				msg="unmatched closing '"+text+"'";
			} else {
				msg="unexpected '"+text+"'";
			}
			return msg;
		}
		// Lexer error: offendingSymbol is null, rewrite common patterns
		return describeLexerError(msg);
	}

	private static String describeLexerError(String msg) {
		// ANTLR lexer errors have the form "token recognition error at: 'X'"
		String prefix="token recognition error at: '";
		if (msg!=null && msg.startsWith(prefix) && msg.endsWith("'")) {
			String text=msg.substring(prefix.length(), msg.length()-1);
			if (text.startsWith("\"")) return "unterminated string";
			text=AntlrReader.truncate(text);
			if (text.startsWith("#")) return "invalid '#' sequence: '"+text+"'";
			if (text.length()==1 && Character.isISOControl(text.charAt(0))) {
				return "unexpected control character (0x"+Integer.toHexString(text.charAt(0))+")";
			}
			return "unexpected '"+text+"'";
		}
		return msg;
	}
}
