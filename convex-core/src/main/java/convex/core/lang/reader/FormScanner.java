package convex.core.lang.reader;

import java.io.IOException;
import java.io.PushbackReader;

/**
 * Finds the end of the next form in a character stream, so that it can be parsed
 * without reading the forms after it.
 *
 * ANTLR has to look one token past a form to rule out a path such as {@code foo/bar}.
 * That would block on interactive input and lose the token, so this scanner looks for
 * the boundary itself and leaves parsing and validation to {@link AntlrReader}.
 */
final class FormScanner {
	private static final int EOF=-1;

	private final PushbackReader in;
	private final StringBuilder text=new StringBuilder();

	private FormScanner(PushbackReader in) {
		this.in=in;
	}

	/**
	 * Consumes source text up to the end of the next form, or to the end of the stream
	 * if that comes first. Reads at most one character past the form, and unreads it.
	 *
	 * @param in Source of characters
	 * @return Text of one form, with any comments and discarded forms before it
	 */
	static String scan(PushbackReader in) throws IOException {
		FormScanner scanner=new FormScanner(in);
		scanner.scanForm();
		return scanner.text.toString();
	}

	private void scanForm() throws IOException {
		int depth=0; // open brackets
		long needed=1; // forms still to come at depth 0
		while (needed>0) {
			int c=in.read();
			if (c==EOF) return;
			if (isWhitespace(c)) {
				if (text.length()>0) append(c);
				continue;
			}
			append(c);

			boolean formEnd=false;
			switch (c) {
				case ';' -> scanComment();
				case '\'', '`' -> {} // applies to the next form
				case '~' -> accept('@');
				case '^' -> needed+=(depth==0)?1:0; // metadata, then the annotated form
				case '(', '[', '{' -> depth++;
				case ')', ']', '}' -> {
					if (depth==0) return; // unmatched, for the parser to report
					depth--;
					formEnd=true;
				}
				case '"' -> {
					scanString();
					formEnd=true;
				}
				case '\\' -> {
					int escaped=in.read(); // may be a delimiter
					if (escaped==EOF) return;
					append(escaped);
					scanAtom(false);
					formEnd=true;
				}
				case '#' -> {
					if (accept('_')) {
						needed+=(depth==0)?1:0; // the discarded form
					} else if (accept('{')||accept('[')) {
						depth++;
					} else {
						int start=text.length();
						scanAtom(false);
						// A tag such as #foo applies to the next form
						formEnd=(text.length()==start)||!isAlpha(text.charAt(start));
					}
				}
				default -> {
					scanAtom(isDigit(c)||((c=='-')&&isDigit(peek())));
					formEnd=true;
				}
			}
			if (formEnd&&(depth==0)) {
				// A path can follow any form directly, e.g. (foo)/bar
				if (accept('/')) scanAtom(false);
				needed--;
			}
		}
	}

	/** Scans the rest of a symbol, number or similar, up to a character that ends it. */
	private void scanAtom(boolean number) throws IOException {
		while (true) {
			int c=in.read();
			if (c==EOF) return;
			if (isWhitespace(c)||("()[]{};".indexOf(c)>=0)||(!number&&("\"'`~^@\\".indexOf(c)>=0))) {
				in.unread(c);
				return;
			}
			append(c);
		}
	}

	private void scanString() throws IOException {
		while (true) {
			int c=in.read();
			if (c==EOF) return;
			append(c);
			if (c=='"') return;
			if (c=='\\') {
				int escaped=in.read();
				if (escaped==EOF) return;
				append(escaped);
			}
		}
	}

	private void scanComment() throws IOException {
		while (true) {
			int c=in.read();
			if (c==EOF) return;
			append(c);
			if ((c=='\n')||(c=='\r')) return;
		}
	}

	private int peek() throws IOException {
		int c=in.read();
		if (c!=EOF) in.unread(c);
		return c;
	}

	/** Consumes the next character only if it is the one expected. */
	private boolean accept(char expected) throws IOException {
		if (peek()!=expected) return false;
		append(in.read());
		return true;
	}

	private void append(int c) {
		text.append((char)c);
	}

	private static boolean isWhitespace(int c) {
		return (c==' ')||(c=='\n')||(c=='\r')||(c=='\t')||(c==',');
	}

	private static boolean isDigit(int c) {
		return (c>='0')&&(c<='9');
	}

	private static boolean isAlpha(int c) {
		return ((c>='a')&&(c<='z'))||((c>='A')&&(c<='Z'));
	}
}
