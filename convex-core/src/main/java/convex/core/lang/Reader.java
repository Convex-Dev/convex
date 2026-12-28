package convex.core.lang;

import java.io.IOException;
import java.io.InputStream;
import java.io.PushbackReader;

import convex.core.cvm.Syntax;
import convex.core.data.ACell;
import convex.core.data.AList;
import convex.core.data.AString;
import convex.core.exceptions.ParseException;
import convex.core.lang.reader.AntlrReader;
import convex.core.util.Utils;

/**
 * Reader implementation which reads CVX format source code and produces a tree
 * of parsed objects.
 * 
 * Supports reading in either raw form (ACell) mode or wrapping with Syntax Objects. The
 * latter is required for source references etc.
 *
 * "Talk is cheap. Show me the code." - Linus Torvalds
 */
public class Reader {
	/**
	 * Parses an expression and returns a Syntax object
	 * 
	 * @param source Source to read as a Syntax object
	 * @return Parsed form
	 */
	public static Syntax readSyntax(String source) {
		return Syntax.create(read(source));
	}

	public static ACell readResource(String path) throws IOException  {
		String source;
		source = Utils.readResourceAsString(path);
		return read(source);
	}
	
	public static ACell readResourceAsData(String path) throws IOException {
		String source = Utils.readResourceAsString(path);
		return read(source);
	}

	/**
	 * Parses an String to returns a list of raw forms
	 * 
	 * @param source Convex data to read
	 * @return List of forms read
	 */
	public static AList<ACell> readAll(String source) {
		return AntlrReader.readAll(source);
	}

	/**
	 * Reads the next form from a stream, leaving everything after it unread. Call
	 * repeatedly to read forms as they arrive, for example from a console or socket.
	 *
	 * <p>Whitespace, comments and forms discarded with {@code #_} are skipped. Blocks until
	 * the form is complete, which takes one following character (such as a newline) or the
	 * end of the stream. The parts of a path such as {@code foo/bar} must be adjacent. Line
	 * numbers in parse errors are relative to the start of the form.</p>
	 *
	 * @param source Source to read from. Use the same instance for each call.
	 * @return Form read (may be nil)
	 * @throws java.io.EOFException If the stream ends with no more forms
	 * @throws ParseException If the next form is invalid or incomplete
	 */
	public static ACell readOne(PushbackReader source) throws IOException {
		return AntlrReader.readOne(source);
	}

	/**
	 * Parses an expression and returns a form as an Object
	 * 
	 * @param source Reader instance to get expression from
	 * @return Parsed form (may be nil)
	 */
	public static ACell read(java.io.Reader source) throws IOException {
		return AntlrReader.read(source);
	}
	
	public static ACell read(InputStream stream) throws IOException {
		return AntlrReader.read(stream);
	}
	
	/**
	 * Parses an expression and returns a canonical Cell representing a form
	 * 
	 * @param source Java source string to read
	 * @return Parsed form (may be nil)
	 */
	@SuppressWarnings("unchecked")
	public static <R extends ACell> R read(String source) {
		return (R) AntlrReader.read(source);
	}

	/**
	 * Parses an expression and returns a canonical Cell representing a form
	 * 
	 * @param source Java source string to read
	 * @return Parsed form (may be nil)
	 */
	@SuppressWarnings("unchecked")
	public static <R extends ACell> R read(AString source) {
		try {
			return (R) read(source.getInputStream());
		} catch (ParseException e) {
			throw e;
		} catch (Exception e) {
			throw new ParseException("Could not read string input: "+e.getMessage(), e);
		}
	}



}
