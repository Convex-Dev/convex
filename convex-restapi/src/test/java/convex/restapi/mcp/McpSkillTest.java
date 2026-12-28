package convex.restapi.mcp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;

import org.junit.jupiter.api.Test;

import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.cvm.Address;
import convex.core.data.Blob;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.data.Vectors;
import convex.core.data.prim.CVMBool;
import convex.core.data.prim.CVMDouble;
import convex.core.data.prim.CVMLong;
import convex.core.lang.RT;
import convex.core.util.JSON;

/** A skill's entry must describe exactly the bytes that clients read. */
public class McpSkillTest {

	private static final String URI = "skill://v/skills/root/workspace/SKILL.md";

	private static AMap<AString, ACell> header(String name, String description) {
		return Maps.of("name", name, "description", description);
	}

	private static McpSkill workspace() {
		return McpSkill.create(URI, header("workspace", "Use a workspace"), "# Workspace\n");
	}

	@Test
	public void testSkillFileAndEntry() throws Exception {
		McpSkill skill = workspace();
		String expected = "---\nname: \"workspace\"\ndescription: \"Use a workspace\"\n---\n\n# Workspace\n";
		assertEquals(expected, text(skill.getSkillFile()));

		byte[] bytes = expected.getBytes(StandardCharsets.UTF_8);
		String digest = "sha256:" + HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
		assertEquals(Maps.of(
			"uri", URI,
			"frontmatter", header("workspace", "Use a workspace"),
			"resources", Vectors.of(Maps.of("uri", URI, "digest", digest, "size", CVMLong.create(bytes.length)))),
			skill.toEntry());
	}

	/** Values that a YAML parser would misread if they were written plainly. */
	@Test
	public void testHeaderValues() {
		AMap<AString, ACell> frontmatter = header("workspace", "Say \"no\": it's # not a comment\\\nline two\u0007\u2028 \u00e9 \uD83D\uDE00");
		frontmatter = frontmatter.assoc(Strings.create("no"), Strings.create("1e5"));
		assertTrue(text(McpSkill.create(URI, frontmatter, "")).startsWith(
			"---\nname: \"workspace\"\n"
			+ "description: \"Say \\\"no\\\": it's # not a comment\\\\\\nline two\\u0007\\u2028 \u00e9 \uD83D\uDE00\"\n"
			+ "\"no\": \"1e5\"\n---\n"));

		assertHeaderLine("\"x\": {\"a b\": [1, true, null, 10000000000.0]}",
			Maps.of("a b", Vectors.of(1, CVMBool.TRUE, null, CVMDouble.create(1e10))));
		assertThrows(IllegalArgumentException.class, () -> assertHeaderLine("", CVMDouble.NaN));
		assertThrows(IllegalArgumentException.class, () -> assertHeaderLine("", Address.create(1)));
	}

	private static void assertHeaderLine(String expected, ACell value) {
		McpSkill skill = McpSkill.create(URI, header("workspace", "d").assoc(Strings.create("x"), value), "");
		assertEquals(expected, text(skill).split("\n")[3]);
	}

	@Test
	public void testInvalidSkills() {
		for (String name : new String[] {"", "Workspace", "-a", "a-", "a--b", "a_b", "a".repeat(65)}) {
			assertThrows(IllegalArgumentException.class,
				() -> McpSkill.create("skill://" + name + "/SKILL.md", header(name, "d"), ""), name);
		}
		for (String uri : new String[] {"skill://other/SKILL.md", "skill://workspace", "skill://my-workspace/SKILL.md",
				"/workspace/SKILL.md", "skill://a?b/workspace/SKILL.md", "skill://a b/workspace/SKILL.md"}) {
			assertThrows(IllegalArgumentException.class,
				() -> McpSkill.create(uri, header("workspace", "d"), ""), uri);
		}
		assertThrows(IllegalArgumentException.class, () -> McpSkill.create(URI, header("workspace", " "), ""));
		assertThrows(IllegalArgumentException.class, () -> McpSkill.create(URI, header("workspace", "d".repeat(1025)), ""));
		assertThrows(IllegalArgumentException.class, () -> McpSkill.create(URI, Maps.of("name", "workspace"), ""));

		AMap<AString, ACell> header = header("workspace", "d");
		McpSkill.create(URI, header.assoc(Strings.create("metadata"), Maps.of("version", "1")), "");
		assertThrows(IllegalArgumentException.class,
			() -> McpSkill.create(URI, header.assoc(Strings.create("metadata"), Maps.of("version", 1)), ""));
		assertThrows(IllegalArgumentException.class,
			() -> McpSkill.create(URI, header.assoc(Strings.create("compatibility"), Strings.create("c".repeat(501))), ""));
	}

	@Test
	public void testSupportingFiles() {
		McpSkill base = McpSkill.create("skill://refunds/SKILL.md", header("refunds", "d"), "");
		McpSkill skill = base.withFile("references/forms.md", "text/markdown", Strings.create("Forms").toBlob());
		assertEquals(1, base.getFiles().size(), "adding a file makes a new skill");
		McpResource file = skill.getFile("skill://refunds/references/forms.md");
		assertEquals(Strings.create("forms.md"), file.getMetadata().get(Strings.create("name")));
		AVector<ACell> resources = RT.ensureVector(skill.toEntry().get(Strings.create("resources")));
		assertEquals(2, resources.count());

		for (String path : new String[] {"", "/a", "a/", "a//b", "../a", "a/./b", "a b", "a?b", "a%zz", "SKILL.md", "references/forms.md"}) {
			assertThrows(IllegalArgumentException.class, () -> skill.withFile(path, "text/plain", Blob.EMPTY), path);
		}
	}

	@Test
	public void testLimits() {
		assertThrows(IllegalArgumentException.class,
			() -> workspace().withFile("big", "application/octet-stream", Blob.wrap(new byte[(int) McpSkill.MAX_TOTAL_BYTES])));

		McpSkill skill = workspace();
		for (int i = 1; i < McpSkill.MAX_FILES; i++) skill = skill.withFile("f" + i, "text/plain", Blob.EMPTY);
		McpSkill full = skill;
		assertEquals(McpSkill.MAX_FILES, full.getFiles().size());
		assertThrows(IllegalArgumentException.class, () -> full.withFile("more", "text/plain", Blob.EMPTY));
	}

	/** Text survives the JSON of a response unchanged, or a client's digest would not match. */
	@Test
	public void testTextSurvivesJson() {
		String awkward = "tab\t cr\r\n nul\u0000 bell\u0007 del\u007f \u2028 \ufeff \u00e9 \uD83D\uDE00 \\ \" /";
		AMap<AString, ACell> contents = McpResource.create("a:b", "b", "text/plain", awkward).toContents();
		AMap<AString, ACell> parsed = JSON.parse(JSON.print(contents).toString());
		assertEquals(awkward, parsed.get(McpProtocol.FIELD_TEXT).toString());
	}

	@Test
	public void testTextOrBlob() {
		Blob invalid = Blob.fromHex("ff00");
		AMap<AString, ACell> contents = McpResource.create("a:b", "b", "text/plain", invalid).toContents();
		assertNull(contents.get(McpProtocol.FIELD_TEXT), "bytes that are not UTF-8 cannot be sent as text");
		assertEquals(Strings.create("/wA="), contents.get(Strings.create("blob")));

		assertNotNull(McpResource.create("a:b", "b", "application/json; charset=utf-8", "{}").toContents().get(McpProtocol.FIELD_TEXT));
		assertFalse(McpResource.create("a:b", "b", "image/png", "text").toContents().containsKey(McpProtocol.FIELD_TEXT));
	}

	private static String text(McpSkill skill) {
		return text(skill.getSkillFile());
	}

	private static String text(McpResource resource) {
		return resource.toContents().get(McpProtocol.FIELD_TEXT).toString();
	}
}
