package convex.util;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.MalformedURLException;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.URL;
import java.net.URLConnection;
import java.net.URLStreamHandler;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.jupiter.api.Test;

import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.Maps;
import convex.core.util.ConfigUtils;

public class ConfigTest {

	
	@Test public void testConfigFiles() throws MalformedURLException, IOException, URISyntaxException {
		ACell cfg=ConfigUtils.readConfig(ConfigTest.class.getResource("/utils/config-test.json"));
		
		assertTrue(cfg instanceof AMap);
	}

	/** Windows does not replace or delete a file that is still open. */
	@Test public void testAConfigReadFromAURLIsClosed() throws Exception {
		AtomicBoolean closed=new AtomicBoolean();
		URL url=URL.of(URI.create("test:config"),new URLStreamHandler() {
			@Override protected URLConnection openConnection(URL opened) {
				return new URLConnection(opened) {
					@Override public void connect() {}
					@Override public InputStream getInputStream() {
						return new ByteArrayInputStream("{port: 1}".getBytes(StandardCharsets.UTF_8)) {
							@Override public void close() { closed.set(true); }
						};
					}
				};
			}
		});
		assertEquals(Maps.of("port",1),ConfigUtils.readConfig(url));
		assertTrue(closed.get());
	}
}
