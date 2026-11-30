package co.edu.uco.ucomap.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.mail.MessagingException;
import jakarta.mail.Session;
import jakarta.mail.internet.MimeMessage;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.mail.MailSendException;
import org.springframework.stereotype.Component;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.Map;
import java.util.Properties;

/** Envía correos con la API REST de Gmail (HTTPS): el plan Hobby de Railway bloquea el SMTP saliente. */
@Slf4j
@Component
public class GmailSender {

    private static final URI TOKEN_URI = URI.create("https://oauth2.googleapis.com/token");
    private static final URI SEND_URI = URI.create("https://gmail.googleapis.com/gmail/v1/users/me/messages/send");
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(8);

    private final String clientId;
    private final String clientSecret;
    private final String refreshToken;
    private final ObjectMapper objectMapper;
    private final URI tokenUri;
    private final URI sendUri;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private final Session session = Session.getInstance(new Properties());

    private String accessToken;
    private Instant accessTokenExpiresAt = Instant.EPOCH;

    @Autowired
    public GmailSender(@Value("${app.mail.gmail.client-id:}") String clientId,
                       @Value("${app.mail.gmail.client-secret:}") String clientSecret,
                       @Value("${app.mail.gmail.refresh-token:}") String refreshToken,
                       ObjectMapper objectMapper) {
        this(clientId, clientSecret, refreshToken, objectMapper, TOKEN_URI, SEND_URI);
    }

    GmailSender(String clientId, String clientSecret, String refreshToken, ObjectMapper objectMapper,
                URI tokenUri, URI sendUri) {
        this.clientId = clientId.strip();
        this.clientSecret = clientSecret.strip();
        this.refreshToken = refreshToken.strip();
        this.objectMapper = objectMapper;
        this.tokenUri = tokenUri;
        this.sendUri = sendUri;
        if (!isConfigured()) {
            log.info("Correo sin configurar (GMAIL_CLIENT_ID / GMAIL_CLIENT_SECRET / GMAIL_REFRESH_TOKEN): no se enviarán correos");
        }
    }

    public boolean isConfigured() {
        return !clientId.isEmpty() && !clientSecret.isEmpty() && !refreshToken.isEmpty();
    }

    public MimeMessage createMimeMessage() {
        return new MimeMessage(session);
    }

    public void send(MimeMessage message) {
        if (!isConfigured()) {
            throw new MailSendException("API de Gmail sin configurar (GMAIL_CLIENT_ID / GMAIL_CLIENT_SECRET / GMAIL_REFRESH_TOKEN)");
        }
        try {
            ByteArrayOutputStream raw = new ByteArrayOutputStream();
            message.writeTo(raw);
            String body = objectMapper.writeValueAsString(
                    Map.of("raw", Base64.getUrlEncoder().encodeToString(raw.toByteArray())));
            HttpResponse<String> res = post(sendUri, "application/json", body, accessToken());
            if (res.statusCode() != 200) {
                throw new MailSendException("Gmail rechazó el envío: HTTP " + res.statusCode() + " " + excerpt(res.body()));
            }
        } catch (IOException | MessagingException e) {
            throw new MailSendException("Fallo al llamar a la API de Gmail: " + e, e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new MailSendException("Envío por la API de Gmail interrumpido", e);
        }
    }

    private synchronized String accessToken() throws IOException, InterruptedException {
        if (accessToken != null && Instant.now().isBefore(accessTokenExpiresAt)) {
            return accessToken;
        }
        String form = "grant_type=refresh_token"
                + "&client_id=" + URLEncoder.encode(clientId, StandardCharsets.UTF_8)
                + "&client_secret=" + URLEncoder.encode(clientSecret, StandardCharsets.UTF_8)
                + "&refresh_token=" + URLEncoder.encode(refreshToken, StandardCharsets.UTF_8);
        HttpResponse<String> res = post(tokenUri, "application/x-www-form-urlencoded", form, null);
        if (res.statusCode() != 200) {
            // invalid_grant = refresh token revocado o vencido: hay que generar otro (README, «Correo»)
            throw new MailSendException("Google no renovó el token de acceso: HTTP " + res.statusCode() + " " + excerpt(res.body()));
        }
        JsonNode json = objectMapper.readTree(res.body());
        accessToken = json.path("access_token").asText();
        // Se renueva un minuto antes para que no venza a mitad de un envío
        accessTokenExpiresAt = Instant.now().plusSeconds(json.path("expires_in").asLong(3600) - 60);
        return accessToken;
    }

    private HttpResponse<String> post(URI uri, String contentType, String body, String bearer)
            throws IOException, InterruptedException {
        HttpRequest.Builder request = HttpRequest.newBuilder(uri)
                .timeout(REQUEST_TIMEOUT)
                .header("Content-Type", contentType)
                .POST(HttpRequest.BodyPublishers.ofString(body));
        if (bearer != null) {
            request.header("Authorization", "Bearer " + bearer);
        }
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private static String excerpt(String body) {
        return body.length() <= 300 ? body : body.substring(0, 300) + "…";
    }
}
