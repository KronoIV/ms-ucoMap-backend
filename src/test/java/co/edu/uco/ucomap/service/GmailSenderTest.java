package co.edu.uco.ucomap.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import jakarta.mail.internet.MimeMessage;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mail.MailSendException;
import org.springframework.mail.javamail.MimeMessageHelper;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class GmailSenderTest {

    private final ObjectMapper objectMapper = new ObjectMapper();
    private final List<String> tokenRequests = new CopyOnWriteArrayList<>();
    private final List<String> sendAuthorizations = new CopyOnWriteArrayList<>();
    private final List<String> sendBodies = new CopyOnWriteArrayList<>();
    private volatile int sendStatus = 200;
    private HttpServer google;

    @BeforeEach
    void startFakeGoogle() throws IOException {
        google = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        google.createContext("/token", ex -> {
            tokenRequests.add(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            respond(ex, 200, "{\"access_token\":\"at-" + tokenRequests.size() + "\",\"expires_in\":3599}");
        });
        google.createContext("/send", ex -> {
            sendAuthorizations.add(ex.getRequestHeaders().getFirst("Authorization"));
            sendBodies.add(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            respond(ex, sendStatus, sendStatus == 200
                    ? "{\"id\":\"m1\",\"labelIds\":[\"SENT\"]}"
                    : "{\"error\":{\"code\":403,\"message\":\"Request had insufficient authentication scopes.\"}}");
        });
        google.start();
    }

    @AfterEach
    void stopFakeGoogle() {
        google.stop(0);
    }

    private static void respond(HttpExchange ex, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().add("Content-Type", "application/json");
        ex.sendResponseHeaders(status, bytes.length);
        ex.getResponseBody().write(bytes);
        ex.close();
    }

    private GmailSender sender(String refreshToken) {
        String base = "http://127.0.0.1:" + google.getAddress().getPort();
        return new GmailSender("client-1", "secret-1", refreshToken, objectMapper,
                URI.create(base + "/token"), URI.create(base + "/send"));
    }

    private static MimeMessage message(GmailSender sender, String to) throws Exception {
        MimeMessage message = sender.createMimeMessage();
        MimeMessageHelper helper = new MimeMessageHelper(message, true, "UTF-8");
        helper.setFrom("ucomap@gmail.com");
        helper.setTo(to);
        helper.setSubject("Restablecer credenciales — UCO Map");
        helper.setText("<p>Enlace</p>", true);
        return message;
    }

    @Test
    void sendsRawMimeWithAccessTokenObtainedFromRefreshToken() throws Exception {
        GmailSender sender = sender("refresh-1");

        sender.send(message(sender, "a@uco.edu.co"));
        sender.send(message(sender, "b@uco.edu.co"));

        assertThat(tokenRequests).hasSize(1);
        assertThat(tokenRequests.get(0)).contains("grant_type=refresh_token", "client_id=client-1",
                "client_secret=secret-1", "refresh_token=refresh-1");
        assertThat(sendAuthorizations).containsExactly("Bearer at-1", "Bearer at-1");
        String raw = objectMapper.readTree(sendBodies.get(1)).path("raw").asText();
        String mime = new String(Base64.getUrlDecoder().decode(raw), StandardCharsets.UTF_8);
        assertThat(mime).contains("From: ucomap@gmail.com", "To: b@uco.edu.co", "<p>Enlace</p>");
    }

    @Test
    void googleRejectionBecomesMailSendExceptionWithItsReason() throws Exception {
        sendStatus = 403;
        GmailSender sender = sender("refresh-1");
        MimeMessage message = message(sender, "a@uco.edu.co");

        assertThatThrownBy(() -> sender.send(message))
                .isInstanceOf(MailSendException.class)
                .hasMessageContaining("HTTP 403")
                .hasMessageContaining("insufficient authentication scopes");
    }

    @Test
    void withoutCredentialsFailsWithoutCallingGoogle() throws Exception {
        GmailSender sender = sender(" ");
        MimeMessage message = message(sender, "a@uco.edu.co");

        assertThat(sender.isConfigured()).isFalse();
        assertThatThrownBy(() -> sender.send(message)).isInstanceOf(MailSendException.class);
        assertThat(tokenRequests).isEmpty();
        assertThat(sendBodies).isEmpty();
    }
}
