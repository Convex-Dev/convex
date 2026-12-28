package convex.dlfs.test;

import static org.junit.jupiter.api.Assertions.*;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse.BodyHandlers;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import convex.auth.did.DID;
import convex.core.crypto.AKeyPair;
import convex.core.data.Blob;
import convex.core.data.Maps;
import convex.core.util.JSON;
import convex.dlfs.DLFSDriveManager;
import convex.dlfs.DLFSDrives;
import convex.dlfs.DLFSServer;
import convex.dlfs.DLFSWatchAPI;
import convex.lattice.fs.DLFS;
import io.javalin.Javalin;

@Timeout(20)
class DLFSWatchAPITest {
	private static HttpRequest.Builder watch(DLFSServer server,String path) {
		return HttpRequest.newBuilder(URI.create("http://127.0.0.1:"+server.getPort()+"/api/v1/dlfs/watch/"+path))
				.timeout(Duration.ofSeconds(5)).header("Accept","text/event-stream");
	}

	private static void event(BufferedReader reader,String kind,String name) throws Exception {
		var data=reader.readLine();
		assertTrue(data.startsWith("data: "),data);
		assertEquals(Maps.of("kind",kind,"name",name),JSON.parse(data.substring(6)));
		assertEquals("",reader.readLine());
	}

	@Test void watchAnAuthorisedDirectoryAcrossComponentAndWebdavEdits() throws Exception {
		var serverKey=AKeyPair.createSeeded(42);
		var user=AKeyPair.createSeeded(43);
		var token=AuthTest.createSelfIssuedJWT(user,120,DID.forKey(serverKey.getAccountKey()).toString());
		var drives=DLFSDrives.create();
		var personal=drives.getOrCreateDrive("home").createDirectory("my notes");
		var anonymous=DLFSDrives.create();
		var other=anonymous.getOrCreateDrive("home").createDirectory("my notes");
		var manager=new DLFSDriveManager(anonymous).mount(DID.forKey(user.getAccountKey()).toString(),drives);
		try (var client=HttpClient.newHttpClient();var server=DLFSServer.createWithAudience(manager,serverKey)) {
			server.setWatchEnabled(true).start(0);
			var request=watch(server,"home/my%20notes").header("Authorization","Bearer "+token).build();
			var response=client.send(request,BodyHandlers.ofInputStream());
			try (var reader=new BufferedReader(new InputStreamReader(response.body(),StandardCharsets.UTF_8))) {
				assertEquals(200,response.statusCode());
				assertTrue(response.headers().firstValue("Content-Type").orElseThrow().startsWith("text/event-stream"));
				assertEquals(": ready",reader.readLine());
				assertEquals("",reader.readLine());
				other.createFile("private");
				drives.drive("home").createFile("sibling");
				var note=personal.createFile("x\"%20");
				event(reader,"create","x\"%20");
				note.setData(Blob.fromHex("ab"));
				event(reader,"modify","x\"%20");
				var remove=HttpRequest.newBuilder(URI.create("http://127.0.0.1:"+server.getPort()+"/dlfs/home/my%20notes/x%22%2520"))
						.header("Authorization","Bearer "+token).DELETE().build();
				assertEquals(204,client.send(remove,BodyHandlers.discarding()).statusCode());
				event(reader,"delete","x\"%20");
				personal.delete();
				assertNull(reader.readLine());
			}
		}
	}

	@Test void noStreamIsServedUnlessEnabled() throws Exception {
		try (var client=HttpClient.newHttpClient();var server=DLFSServer.createEphemeral()) {
			server.getDriveManager().createDrive(null,"home");
			server.start(0);
			var base="http://127.0.0.1:"+server.getPort();
			var webdav=HttpRequest.newBuilder(URI.create(base+"/dlfs/home")).build();
			assertEquals(200,client.send(webdav,BodyHandlers.discarding()).statusCode());
			var response=client.send(watch(server,"home").build(),BodyHandlers.ofString());
			assertEquals(404,response.statusCode());
			// With no route there is not even a check of credentials or Accept
			assertEquals(404,client.send(watch(server,"home").header("Authorization","Bearer invalid").build(),BodyHandlers.discarding()).statusCode());
			assertEquals(404,client.send(watch(server,"home").setHeader("Accept","application/json").build(),BodyHandlers.discarding()).statusCode());
			assertThrows(IllegalStateException.class,() -> server.setWatchEnabled(true));
		}
	}

	@Test void rejectInvalidRequestsAndStopAnIdleStream() throws Exception {
		try (var client=HttpClient.newHttpClient();var server=DLFSServer.createEphemeral()) {
			server.getDriveManager().createDrive(null,"home");
			server.setWatchEnabled(true).start(0);
			assertEquals(406,client.send(watch(server,"home").setHeader("Accept","application/json").build(),BodyHandlers.discarding()).statusCode());
			assertEquals(401,client.send(watch(server,"home").header("Authorization","Bearer invalid").build(),BodyHandlers.discarding()).statusCode());
			assertEquals(404,client.send(watch(server,"home/missing").build(),BodyHandlers.discarding()).statusCode());
			var response=client.send(watch(server,"home").build(),BodyHandlers.ofInputStream());
			try (var reader=new BufferedReader(new InputStreamReader(response.body(),StandardCharsets.UTF_8))) {
				assertEquals(": ready",reader.readLine());
				assertEquals("",reader.readLine());
				server.close();
				assertNull(reader.readLine());
			}
		}
	}

	@Test void embedOnACustomRouteAndRevokeAccessBeforeDelivery() throws Exception {
		var allowed=new AtomicBoolean();
		try (var fs=DLFS.create();var client=HttpClient.newHttpClient();var streams=new DLFSWatchAPI()) {
			var app=Javalin.create(config->config.routes.get("/updates",
					ctx->streams.watch(ctx,fs.getRoot(),allowed::get))).start("127.0.0.1",0);
			try {
				var request=HttpRequest.newBuilder(URI.create("http://127.0.0.1:"+app.port()+"/updates"))
						.timeout(Duration.ofSeconds(5)).header("Accept","text/event-stream").build();
				assertEquals(403,client.send(request,BodyHandlers.discarding()).statusCode());
				allowed.set(true);
				var response=client.send(request,BodyHandlers.ofInputStream());
				try (var reader=new BufferedReader(new InputStreamReader(response.body(),StandardCharsets.UTF_8))) {
					assertEquals(": ready",reader.readLine());
					assertEquals("",reader.readLine());
					allowed.set(false);
					java.nio.file.Files.createFile(fs.getPath("/hidden"));
					assertNull(reader.readLine());
				}
			} finally {
				streams.close();
				app.stop();
			}
		}
	}
}
