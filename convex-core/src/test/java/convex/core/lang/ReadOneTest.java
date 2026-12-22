package convex.core.lang;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.EOFException;
import java.io.IOException;
import java.io.PushbackReader;
import java.io.StringReader;
import java.io.StringWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;

import convex.core.data.ACell;
import convex.core.data.Lists;
import convex.core.exceptions.ParseException;

/** Tests for reading one form at a time from a stream. */
public class ReadOneTest {

	private static PushbackReader source(String s) {
		return new PushbackReader(new StringReader(s));
	}

	private static List<ACell> readEach(String s) throws IOException {
		PushbackReader in=source(s);
		ArrayList<ACell> forms=new ArrayList<>();
		while (true) {
			try {
				forms.add(Reader.readOne(in));
			} catch (EOFException e) {
				return forms;
			}
		}
	}

	private static void checkSameAsReadAll(String s) throws IOException {
		assertEquals(Reader.readAll(s),Lists.create(readEach(s)),s);
	}

	@Test void matchesReadAll() throws IOException {
		for (String s:new String[] {
				"", "  ,\n", "; only a comment", "#_ignored", "nil nil", "1 -2 3.5 -1e3 - -foo",
				"(+ 1 2)(+ 3 4)", "[1 [2 {3 #{4}}]] x", "foo\"bar\"[baz]:k", "a'b`c~d ~@e ~@(f) @g @g/h",
				"'x '(1) ''y", "^:a b ^{:c (d)} [e] f", "^^:a b c d", "#_a b #_ #_ c d e #_(f) g",
				"foo/bar #8/baz (f)/x/y \"s\"/z #_a/b c / d", "#%foo ##NaN #12 #[00] 0x12ab #{1} #{}",
				"#Index {} 1", "\"a ) \\\" ; b\" 2", "\\( \\) \\\" \\; \\newline \\u0041 \\a(b)",
				"(\\( \\\" \")\" ; )\n 1) 2", "a;b\nc ;d\r\ne", "true false :kw :kw/x"}) {
			checkSameAsReadAll(s);
		}
	}

	@Test void matchesReadAllOnShippedSource() throws IOException {
		List<Path> files;
		try (var paths=Files.walk(Path.of("src"))) {
			files=paths.filter(p -> p.toString().endsWith(".cvx")).toList();
		}
		assertTrue(files.size()>20);
		for (Path p:files) checkSameAsReadAll(Files.readString(p));
	}

	@Test void leavesTheRestUnread() throws IOException {
		PushbackReader in=source("(+ 1 2) rest )");
		assertEquals(Reader.<ACell>read("(+ 1 2)"),Reader.readOne(in));
		StringWriter rest=new StringWriter();
		in.transferTo(rest);
		assertEquals(" rest )",rest.toString());
	}

	@Test void doesNotWaitForTheNextForm() throws IOException {
		// Fails if anything after the newline is requested
		PushbackReader in=new PushbackReader(new java.io.Reader() {
			private final String line="(def a\n 1)\n";
			private int pos=0;
			@Override public int read(char[] buf, int off, int len) {
				if (pos>=line.length()) throw new AssertionError("Read past the form");
				buf[off]=line.charAt(pos++);
				return 1;
			}
			@Override public void close() {}
		});
		assertEquals(Reader.<ACell>read("(def a 1)"),Reader.readOne(in));
	}

	@Test void rejectsInvalidForms() {
		for (String s:new String[] {"(1 2", "\"abc", "'", "^:a", "^:a b #_", "#foo", ")", "(]", "\\", "1'a", "#1:a", "#"}) {
			PushbackReader in=source(s);
			assertThrows(ParseException.class,() -> {
				while (true) Reader.readOne(in);
			},s);
		}
	}

	@Test void continuesAfterAnInvalidForm() throws IOException {
		PushbackReader in=source("(1 ] 2");
		assertThrows(ParseException.class,() -> Reader.readOne(in));
		assertEquals(Reader.<ACell>read("2"),Reader.readOne(in));
	}
}
