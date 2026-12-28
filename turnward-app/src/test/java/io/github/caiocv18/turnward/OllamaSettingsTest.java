package io.github.caiocv18.turnward;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.caiocv18.turnward.adapter.llm.LlmConfiguration;
import io.github.caiocv18.turnward.application.llm.LlmMessage;
import io.github.caiocv18.turnward.application.llm.LlmRequest;
import io.github.caiocv18.turnward.application.llm.LlmResponse;
import io.github.caiocv18.turnward.application.port.LlmPort;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * What {@code application-worker.yml} makes of a model call, read from the socket: no database, and only the read
 * timeout is shortened.
 */
@SpringBootTest(classes = OllamaSettingsTest.ModelOnly.class, properties = "spring.http.clients.read-timeout=2s")
@ActiveProfiles("worker")
class OllamaSettingsTest {

    private static final FakeOllama OLLAMA = new FakeOllama();

    @Autowired
    private LlmPort llm;

    @DynamicPropertySource
    static void ollama(DynamicPropertyRegistry registry) {
        registry.add("spring.ai.ollama.base-url", OLLAMA::baseUrl);
    }

    @BeforeEach
    void forgetTheOtherTests() {
        OLLAMA.requests.clear();
    }

    @AfterAll
    static void stopOllama() throws IOException {
        OLLAMA.server.close();
    }

    private LlmResponse ask() {
        return llm.call(new LlmRequest("You handle incidents.", List.of(new LlmMessage.User("Alert")), List.of()));
    }

    @Test
    void asksTheDefaultModelWithAFixedContextAndNoThinking() {
        OLLAMA.behaviour = Behaviour.ANSWER;

        assertThat(ask()).isEqualTo(new LlmResponse("Done.", 7, 2, List.of()));

        assertThat(llm.model()).isEqualTo("qwen3:1.7b");
        assertThat(OLLAMA.requests).singleElement().asString()
                .startsWith("POST /api/chat")
                .contains("\"model\":\"qwen3:1.7b\"", "\"num_ctx\":8192", "\"think\":false", "\"stream\":false");
    }

    /** The poller owns the waiting: a second attempt here would hold its only thread and hide a failed call. */
    @Test
    void aServerErrorIsNotRetried() {
        OLLAMA.behaviour = Behaviour.REFUSE;

        assertThatThrownBy(this::ask).hasMessageContaining("503").hasMessageContaining("loading");

        assertThat(OLLAMA.requests).hasSize(1);
    }

    @Test
    void aConnectionThatBreaksIsNotRetried() {
        OLLAMA.behaviour = Behaviour.HANG_UP;

        assertThatThrownBy(this::ask).isInstanceOf(RuntimeException.class);

        assertThat(OLLAMA.requests).hasSize(1);
    }

    @Test
    void aModelThatNeverAnswersIsGivenUpAtTheReadTimeoutAndNotRetried() {
        OLLAMA.behaviour = Behaviour.STALL;

        assertThatThrownBy(this::ask).isInstanceOf(RuntimeException.class);

        assertThat(OLLAMA.requests).hasSize(1);
    }

    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration(exclude = DataSourceAutoConfiguration.class)
    @Import(LlmConfiguration.class)
    static class ModelOnly {
    }

    private enum Behaviour { ANSWER, REFUSE, HANG_UP, STALL }

    /** Raw sockets, because an HTTP server cannot hang up without answering. One request per connection. */
    private static final class FakeOllama {

        private final ServerSocket server;
        private final List<String> requests = new CopyOnWriteArrayList<>();
        private volatile Behaviour behaviour = Behaviour.ANSWER;

        FakeOllama() {
            try {
                server = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
            Thread.ofVirtual().start(this::serve);
        }

        String baseUrl() {
            return "http://127.0.0.1:" + server.getLocalPort();
        }

        private void serve() {
            while (!server.isClosed()) {
                try {
                    Socket connection = server.accept();
                    Thread.ofVirtual().start(() -> handle(connection));
                } catch (IOException closed) {
                    return;
                }
            }
        }

        private void handle(Socket connection) {
            try (connection) {
                requests.add(read(connection.getInputStream()));
                switch (behaviour) {
                    case ANSWER -> answer(connection, "200 OK", """
                            {"model": "qwen3:1.7b", "created_at": "2026-12-28T12:00:00Z", "done": true,
                             "done_reason": "stop", "prompt_eval_count": 7, "eval_count": 2,
                             "message": {"role": "assistant", "content": "Done."}}""");
                    case REFUSE -> answer(connection, "503 Service Unavailable", "{\"error\": \"loading\"}");
                    case HANG_UP -> { }
                    // Until the client gives up and closes its side.
                    case STALL -> connection.getInputStream().read();
                }
            } catch (IOException clientGone) {
                // The client gave up, which is what the stalled call is about.
            }
        }

        private static String read(InputStream in) throws IOException {
            StringBuilder request = new StringBuilder();
            while (request.indexOf("\r\n\r\n") < 0) {
                request.append((char) in.read());
            }
            String head = request.toString();
            if (head.toLowerCase().contains("transfer-encoding: chunked")) {
                while (!request.toString().endsWith("0\r\n\r\n")) {
                    request.append((char) in.read());
                }
                return request.toString();
            }
            String length = head.lines().filter(line -> line.toLowerCase().startsWith("content-length:"))
                    .findFirst().orElse("content-length: 0").split(":")[1].trim();
            return head + new String(in.readNBytes(Integer.parseInt(length)), StandardCharsets.UTF_8);
        }

        private static void answer(Socket connection, String status, String body) throws IOException {
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            connection.getOutputStream().write("""
                    HTTP/1.1 %s\r
                    Content-Type: application/json\r
                    Content-Length: %d\r
                    Connection: close\r
                    \r
                    """.formatted(status, bytes.length).getBytes(StandardCharsets.US_ASCII));
            connection.getOutputStream().write(bytes);
            connection.getOutputStream().flush();
        }
    }
}
