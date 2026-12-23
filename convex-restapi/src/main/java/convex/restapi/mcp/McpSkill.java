package convex.restapi.mcp;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

import convex.core.crypto.Hashing;
import convex.core.data.ABlob;
import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.Maps;
import convex.core.data.StringShort;
import convex.core.data.Strings;
import convex.core.data.Vectors;
import convex.core.data.prim.CVMLong;
import convex.core.lang.RT;

/**
 * An Agent Skill served over MCP: a {@code SKILL.md} file and any supporting files.
 *
 * <p>Writes {@code SKILL.md} from its frontmatter and Markdown, so the digest, the size
 * and the frontmatter that clients verify always describe the bytes they read.
 * Immutable: {@link #withFile} returns a new skill.</p>
 *
 * @see <a href="https://modelcontextprotocol.io/extensions/skills">MCP Skills extension</a>
 * @see <a href="https://agentskills.io/specification">Agent Skills specification</a>
 */
public class McpSkill {

	/** File name, in a skill's root directory, of its instructions */
	public static final String SKILL_FILE = "SKILL.md";

	/** Most files a skill may have, including {@code SKILL.md}: every client accepts this many */
	public static final int MAX_FILES = 512;

	/** Most bytes a skill's files may have in total: every client accepts this many */
	public static final long MAX_TOTAL_BYTES = 16L * 1024 * 1024;

	private static final int MAX_NAME_LENGTH = 64;
	private static final int MAX_DESCRIPTION_LENGTH = 1024;
	private static final int MAX_COMPATIBILITY_LENGTH = 500;
	private static final StringShort FIELD_COMPATIBILITY = Strings.intern("compatibility");
	private static final StringShort FIELD_METADATA = Strings.intern("metadata");
	private static final Pattern NAME = Pattern.compile("[a-z0-9]+(-[a-z0-9]+)*");
	private static final Pattern PATH_SEGMENT = Pattern.compile("([A-Za-z0-9._~!$&'()*+,;=:@-]|%[0-9A-Fa-f]{2})+");

	private static final StringShort FIELD_FRONTMATTER = Strings.intern("frontmatter");
	private static final StringShort FIELD_RESOURCES = Strings.intern("resources");
	private static final StringShort FIELD_DIGEST = Strings.intern("digest");
	private static final StringShort FIELD_SIZE = Strings.intern("size");

	private final String uri;
	private final String name;
	private final AMap<AString, ACell> frontmatter;
	/** Files by URI, SKILL.md first */
	private final Map<String, McpResource> files;

	private McpSkill(String uri, String name, AMap<AString, ACell> frontmatter, Map<String, McpResource> files) {
		this.uri = uri;
		this.name = name;
		this.frontmatter = frontmatter;
		this.files = files;
	}

	/**
	 * Creates a skill with only a {@code SKILL.md}.
	 *
	 * @param uri URI of the skill's {@code SKILL.md}, such as
	 *        {@code skill://acme/refunds/SKILL.md}. The last directory is the skill's name.
	 * @param frontmatter Header fields: {@code name}, {@code description} and any others,
	 *        with string keys and JSON values
	 * @param markdown The instructions that follow the header
	 * @return The skill
	 * @throws IllegalArgumentException if the skill does not meet the Agent Skills or MCP
	 *         Skills rules
	 */
	public static McpSkill create(String uri, AMap<AString, ACell> frontmatter, String markdown) {
		AString nameCell = RT.ensureString(frontmatter.get(McpProtocol.FIELD_NAME));
		if (nameCell == null) throw new IllegalArgumentException("Skill frontmatter needs a 'name' string");
		String name = nameCell.toString();
		if ((name.length() > MAX_NAME_LENGTH) || !NAME.matcher(name).matches()) {
			throw new IllegalArgumentException("Skill name must be 1 to " + MAX_NAME_LENGTH
				+ " lowercase letters, digits and single hyphens: " + name);
		}
		AString description = checkText(frontmatter, McpResource.FIELD_DESCRIPTION, MAX_DESCRIPTION_LENGTH, name);
		// A client may refuse the whole list for one skill that breaks these rules
		if (frontmatter.containsKey(FIELD_COMPATIBILITY)) {
			checkText(frontmatter, FIELD_COMPATIBILITY, MAX_COMPATIBILITY_LENGTH, name);
		}
		if (frontmatter.containsKey(FIELD_METADATA) && !isStringMap(frontmatter.get(FIELD_METADATA))) {
			throw new IllegalArgumentException("Skill 'metadata' must map strings to strings: " + name);
		}
		validateUri(uri, name);

		AString text = Strings.create(SkillYaml.header(frontmatter) + "\n" + markdown);
		McpResource skillFile = new McpResource(Maps.of(
			McpProtocol.FIELD_URI, uri,
			McpProtocol.FIELD_NAME, name,
			McpResource.FIELD_DESCRIPTION, description,
			McpResource.FIELD_MIME_TYPE, "text/markdown"), text.toBlob());
		return new McpSkill(uri, name, frontmatter, checkLimits(name, Map.of(), skillFile));
	}

	/**
	 * Adds a supporting file, such as a reference document or a script.
	 *
	 * @param path Path within the skill's directory, such as {@code references/forms.md},
	 *        percent-encoded as in a URI
	 * @param mimeType MIME type of the content
	 * @param content Content in bytes
	 * @return A skill that also has the file
	 * @throws IllegalArgumentException if the path is not valid or already used, or the
	 *         skill would have more than {@link #MAX_FILES} files or {@link #MAX_TOTAL_BYTES}
	 */
	public McpSkill withFile(String path, String mimeType, ABlob content) {
		String[] segments = path.split("/", -1);
		for (String segment : segments) {
			if (segment.equals(".") || segment.equals("..") || !PATH_SEGMENT.matcher(segment).matches()) {
				throw new IllegalArgumentException("Invalid skill file path: " + path);
			}
		}
		String fileUri = rootOf(uri) + path;
		if (files.containsKey(fileUri)) throw new IllegalArgumentException("Skill already has a file at " + path);
		McpResource file = McpResource.create(fileUri, segments[segments.length - 1], mimeType, content);
		return new McpSkill(uri, name, frontmatter, checkLimits(name, files, file));
	}

	private static AString checkText(AMap<AString, ACell> frontmatter, AString field, int maxLength, String name) {
		AString value = RT.ensureString(frontmatter.get(field));
		if ((value == null) || value.isBlank()) {
			throw new IllegalArgumentException("Skill '" + field + "' must be a string with text: " + name);
		}
		String text = value.toString();
		if (text.codePointCount(0, text.length()) > maxLength) {
			throw new IllegalArgumentException("Skill '" + field + "' is longer than " + maxLength + " characters: " + name);
		}
		return value;
	}

	private static boolean isStringMap(ACell value) {
		if (!(value instanceof AMap<?, ?> map)) return false;
		for (long i = 0; i < map.count(); i++) {
			if (!(map.entryAt(i).getKey() instanceof AString) || !(map.entryAt(i).getValue() instanceof AString)) return false;
		}
		return true;
	}

	private static Map<String, McpResource> checkLimits(String name, Map<String, McpResource> files, McpResource added) {
		Map<String, McpResource> result = new LinkedHashMap<>(files);
		result.put(added.getUri(), added);
		if (result.size() > MAX_FILES) {
			throw new IllegalArgumentException("Skill has more than " + MAX_FILES + " files: " + name);
		}
		long total = 0;
		for (McpResource file : result.values()) total += file.getContent().count();
		if (total > MAX_TOTAL_BYTES) {
			throw new IllegalArgumentException("Skill has more than " + MAX_TOTAL_BYTES + " bytes: " + name);
		}
		return result;
	}

	private static void validateUri(String uri, String name) {
		URI parsed;
		try {
			parsed = new URI(uri);
		} catch (URISyntaxException e) {
			throw new IllegalArgumentException("Invalid skill URI: " + uri, e);
		}
		// The name may be the whole authority, as in skill://refunds/SKILL.md
		if ((parsed.getScheme() == null) || (parsed.getRawQuery() != null) || (parsed.getRawFragment() != null)
				|| !uri.endsWith("/" + name + "/" + SKILL_FILE)) {
			throw new IllegalArgumentException("Skill URI must end with /" + name + "/" + SKILL_FILE + ": " + uri);
		}
	}

	/** The directory of a {@code SKILL.md} URI, with its trailing slash. */
	private static String rootOf(String uri) {
		return uri.substring(0, uri.length() - SKILL_FILE.length());
	}

	/** Gets the URI of this skill's {@code SKILL.md}, which identifies it on its server. */
	public String getUri() {
		return uri;
	}

	public String getName() {
		return name;
	}

	public AMap<AString, ACell> getFrontmatter() {
		return frontmatter;
	}

	/** Gets this skill's files, {@code SKILL.md} first. */
	public List<McpResource> getFiles() {
		return List.copyOf(files.values());
	}

	/** Gets this skill's {@code SKILL.md}. */
	public McpResource getSkillFile() {
		return files.get(uri);
	}

	/**
	 * Gets a file of this skill by URI.
	 * @return The file, or null if this skill has none there
	 */
	public McpResource getFile(String fileUri) {
		return files.get(fileUri);
	}

	/** Builds this skill's entry for {@code skills/list} and {@code skills/get}. */
	public AMap<AString, ACell> toEntry() {
		AVector<AMap<AString, ACell>> resources = Vectors.empty();
		for (McpResource file : files.values()) {
			ABlob content = file.getContent();
			resources = resources.conj(Maps.of(
				McpProtocol.FIELD_URI, file.getUri(),
				FIELD_DIGEST, "sha256:" + Hashing.sha256(content).toHexString(),
				FIELD_SIZE, CVMLong.create(content.count())));
		}
		return Maps.of(
			McpProtocol.FIELD_URI, uri,
			FIELD_FRONTMATTER, frontmatter,
			FIELD_RESOURCES, resources);
	}
}
