package convex.restapi.mcp;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.util.Base64;

import convex.core.data.ABlob;
import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.Maps;
import convex.core.data.StringShort;
import convex.core.data.Strings;
import convex.core.lang.RT;

/**
 * An MCP resource: metadata for {@code resources/list}, and content for
 * {@code resources/read}.
 *
 * <p>Override {@link #getContent()} for content that is produced when it is read.</p>
 */
public class McpResource {

	static final StringShort FIELD_MIME_TYPE = Strings.intern("mimeType");
	static final StringShort FIELD_DESCRIPTION = Strings.intern("description");
	private static final StringShort FIELD_BLOB = Strings.intern("blob");

	private final AMap<AString, ACell> metadata;
	private final String uri;
	private final ABlob content;

	/**
	 * Creates a resource.
	 *
	 * @param metadata Resource definition, as {@code resources/list} returns it; needs
	 *        {@code uri} and {@code name}
	 * @param content Content in bytes, or null if {@link #getContent()} is overridden
	 */
	public McpResource(AMap<AString, ACell> metadata, ABlob content) {
		AString uriCell = RT.ensureString(metadata.get(McpProtocol.FIELD_URI));
		if (uriCell == null) throw new IllegalArgumentException("Resource metadata missing 'uri'");
		if (RT.ensureString(metadata.get(McpProtocol.FIELD_NAME)) == null) {
			throw new IllegalArgumentException("Resource metadata missing 'name'");
		}
		this.metadata = metadata;
		this.uri = uriCell.toString();
		this.content = content;
	}

	/**
	 * Creates a resource with fixed content.
	 *
	 * @param uri Resource URI
	 * @param name Resource name
	 * @param mimeType MIME type of the content
	 * @param content Content in bytes
	 * @return The resource
	 */
	public static McpResource create(String uri, String name, String mimeType, ABlob content) {
		return new McpResource(Maps.of(
			McpProtocol.FIELD_URI, uri,
			McpProtocol.FIELD_NAME, name,
			FIELD_MIME_TYPE, mimeType), content);
	}

	/**
	 * Creates a resource with fixed text.
	 *
	 * @param uri Resource URI
	 * @param name Resource name
	 * @param mimeType MIME type of the text
	 * @param text Text content, served as UTF-8
	 * @return The resource
	 */
	public static McpResource create(String uri, String name, String mimeType, String text) {
		return create(uri, name, mimeType, Strings.create(text).toBlob());
	}

	public String getUri() {
		return uri;
	}

	public AMap<AString, ACell> getMetadata() {
		return metadata;
	}

	/**
	 * Gets the content in bytes. Called once for each read.
	 */
	public ABlob getContent() {
		return content;
	}

	/**
	 * Builds this resource's entry in a {@code resources/read} result: text if the
	 * content is valid UTF-8 and its MIME type does not say otherwise, else Base64.
	 */
	AMap<AString, ACell> toContents() {
		ABlob bytes = getContent();
		if (bytes == null) throw new IllegalStateException("Resource has no content: " + uri);
		AMap<AString, ACell> contents = Maps.of(McpProtocol.FIELD_URI, uri);
		AString mimeType = RT.ensureString(metadata.get(FIELD_MIME_TYPE));
		if (mimeType != null) contents = contents.assoc(FIELD_MIME_TYPE, mimeType);

		if (((mimeType == null) || isTextType(mimeType.toString())) && isUTF8(bytes)) {
			return contents.assoc(McpProtocol.FIELD_TEXT, Strings.create(bytes));
		}
		return contents.assoc(FIELD_BLOB, Strings.create(Base64.getEncoder().encodeToString(bytes.getBytes())));
	}

	private static boolean isTextType(String mimeType) {
		int end = mimeType.indexOf(';');
		String type = ((end < 0) ? mimeType : mimeType.substring(0, end)).trim().toLowerCase(java.util.Locale.ROOT);
		return type.startsWith("text/")
			|| type.endsWith("json") || type.endsWith("xml") || type.endsWith("yaml")
			|| type.endsWith("javascript");
	}

	private static boolean isUTF8(ABlob bytes) {
		try {
			// A new decoder reports malformed input, where String would replace it
			StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes.getBytes()));
			return true;
		} catch (CharacterCodingException e) {
			return false;
		}
	}
}
