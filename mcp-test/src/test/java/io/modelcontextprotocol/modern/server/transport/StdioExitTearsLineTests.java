/*
 * Copyright 2026-2026 the original author or authors.
 */

package io.modelcontextprotocol.modern.server.transport;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import io.modelcontextprotocol.json.McpJsonDefaults;
import io.modelcontextprotocol.json.McpJsonMapper;
import org.junit.jupiter.api.RepeatedTest;

import static io.modelcontextprotocol.modern.server.ModernTestFixtures.meta;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * The stdio server process ({@code StdioTestServer}, which serves with
 * {@code new StdioMcpTransport(...).start().block()} as docs/server-modern.md shows) is
 * writing a response line larger than the pipe when the client closes the server's stdin,
 * the client side of the stdio shutdown. The client then stops reading for a while and
 * afterwards reads stdout to EOF. Every line it reads must be a whole JSON-RPC message:
 * "The server MUST NOT write anything to its stdout that is not a valid MCP message".
 *
 * <p>
 * The pause (system property {@code stdio.tornLine.pauseMs}, default 700 ms) must outlast
 * the server's exit after EOF for the line to be torn; with a short pause the client
 * drains the pipe before the server exits. {@link StdioMcpTransport#closeGracefully()}
 * waits for the line being written for at most
 * {@code StdioMcpTransport.CLOSE_WRITER_DRAIN_TIMEOUT} (500 ms), so a client that stops
 * reading for longer than that can still see a torn line; this test does not assert that
 * case.
 */
class StdioExitTearsLineTests {

	// 1 MiB of result text, far above a 64 KiB pipe.
	private static final int TEXT_BYTES = 1 << 20;

	// How long the client stops reading after closing stdin.
	private static final long PAUSE_MS = Long.getLong("stdio.tornLine.pauseMs", 700);

	// Package-private in io.modelcontextprotocol.modern.client, so it is named here.
	private static final String SERVER_CLASS = "io.modelcontextprotocol.modern.client.StdioTestServer";

	private final McpJsonMapper jsonMapper = McpJsonDefaults.getMapper();

	@RepeatedTest(5)
	void serverExitAfterEofLeavesNoPartialLine() throws Exception {
		String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
		Process server = new ProcessBuilder(java, "-cp", System.getProperty("java.class.path"), SERVER_CLASS)
			.redirectError(ProcessBuilder.Redirect.DISCARD)
			.start();
		try {
			// The server's default tool answers with its own name as the text.
			String name = "x".repeat(TEXT_BYTES);
			Map<String, Object> call = Map.of("jsonrpc", "2.0", "id", 1, "method", "tools/call", "params",
					Map.of("_meta", meta(), "name", name));
			OutputStream toServer = server.getOutputStream();
			toServer.write((this.jsonMapper.writeValueAsString(call) + "\n").getBytes(StandardCharsets.UTF_8));
			toServer.flush();

			InputStream fromServer = server.getInputStream();
			ByteArrayOutputStream read = new ByteArrayOutputStream();
			// The response has started: the writer is inside the line.
			int first = fromServer.read();
			assertThat(first).isNotNegative();
			read.write(first);

			toServer.close(); // EOF on the server's stdin
			Thread.sleep(PAUSE_MS); // not reading for a while
			read.writeBytes(fromServer.readAllBytes()); // then read stdout to EOF
			assertThat(server.waitFor(20, TimeUnit.SECONDS)).isTrue();

			String output = read.toString(StandardCharsets.UTF_8);
			System.out.println("bytes=" + output.length() + " endsWithNewline=" + output.endsWith("\n") + " exit="
					+ server.exitValue() + " pauseMs=" + PAUSE_MS);
			assertThat(output).as("stdout ends with a whole line").endsWith("\n");
			for (String line : output.split("\n")) {
				Map<?, ?> message = this.jsonMapper.readValue(line, Map.class);
				assertThat(message.get("id")).isEqualTo(1);
			}
		}
		finally {
			server.destroyForcibly().waitFor();
		}
	}

}
