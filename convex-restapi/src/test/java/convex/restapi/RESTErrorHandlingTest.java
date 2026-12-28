package convex.restapi;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;

import org.junit.jupiter.api.Test;

import convex.restapi.test.ARESTTest;

/**
 * Tests that an Error thrown while handling a request stays within that request
 * and is logged briefly.
 */
public class RESTErrorHandlingTest extends ARESTTest {

	@Test
	public void testErrorDescriptionIsOneShortLine() {
		Error deep=null;
		try {
			recurse();
		} catch (StackOverflowError e) {
			deep=e;
		}
		String description=RESTServer.describeError(deep);
		assertTrue(description.startsWith("java.lang.StackOverflowError"),description);
		assertFalse(description.contains("\n"));
		assertTrue(description.length()<=300);

		String multiLine=RESTServer.describeError(new AssertionError("first\nsecond"));
		assertFalse(multiLine.contains("\n"));
	}

	private static void recurse() {
		recurse();
	}

	@Test
	public void testDeeplyNestedQueryFailsOnlyItsOwnRequest() throws Exception {
		// Deep enough to overflow the stack of the thread that reads it
		String source="(".repeat(200000);
		HttpResponse<String> response=postQuery(source);
		int status=response.statusCode();
		assertTrue((status==400)||(status==500),"status "+status);

		// The server carries on
		HttpResponse<String> next=postQuery("(+ 1 2)");
		assertEquals(200,next.statusCode());
		assertTrue(next.body().contains("3"));
	}

	private HttpResponse<String> postQuery(String source) throws Exception {
		String body="{\"address\":\"#11\",\"source\":\""+source+"\"}";
		HttpRequest request=HttpRequest.newBuilder(URI.create(API_PATH+"/query"))
				.header("Content-Type","application/json")
				.POST(HttpRequest.BodyPublishers.ofString(body))
				.build();
		return httpClient.send(request,HttpResponse.BodyHandlers.ofString());
	}
}
