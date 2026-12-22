package com.evcharging.evcharging.service;

import com.evcharging.evcharging.exception.EmailSendException;
import jakarta.mail.MessagingException;
import jakarta.mail.internet.MimeMessage;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.mail.MailException;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.mail.javamail.MimeMessageHelper;
import org.springframework.stereotype.Service;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

// Real SMTP delivery via JavaMailSender - see application.properties for the
// MailHog-by-default dev configuration and AUTHENTICATION_DESIGN.md section
// 6 for why this must fail loudly rather than pretend to succeed.
@Service
public class EmailService {

    private static final Logger log = LoggerFactory.getLogger(EmailService.class);

    private final JavaMailSender mailSender;
    private final String fromAddress;

    // Optional Brevo HTTP API key. Free hosts (e.g. Render free tier) block
    // outbound SMTP ports, so when this is set OTP mail goes over HTTPS instead.
    private final String brevoApiKey;
    // Demo mode for free hosting with no mail provider: OTP is written to the
    // server log instead of emailed. Off unless MAIL_LOG_ONLY=true.
    @Value("${app.mail.log-only:false}")
    private boolean logOnly;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();

    public EmailService(JavaMailSender mailSender,
                        @Value("${app.mail.from}") String fromAddress,
                        @Value("${app.mail.brevo-api-key:}") String brevoApiKey) {
        this.mailSender = mailSender;
        this.fromAddress = fromAddress;
        this.brevoApiKey = brevoApiKey;
    }

    private void sendViaBrevo(String to, String subject, String html) {
        String body = "{\"sender\":{\"email\":" + json(fromAddress) + ",\"name\":\"EV Charging\"},"
                + "\"to\":[{\"email\":" + json(to) + "}],"
                + "\"subject\":" + json(subject) + ",\"htmlContent\":" + json(html) + "}";
        try {
            HttpRequest req = HttpRequest.newBuilder(URI.create("https://api.brevo.com/v3/smtp/email"))
                    .timeout(Duration.ofSeconds(15))
                    .header("api-key", brevoApiKey)
                    .header("content-type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(body))
                    .build();
            HttpResponse<String> res = http.send(req, HttpResponse.BodyHandlers.ofString());
            if (res.statusCode() / 100 != 2) {
                throw new IllegalStateException("Brevo HTTP " + res.statusCode() + ": " + res.body());
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new EmailSendException(e);
        } catch (java.io.IOException | RuntimeException e) {
            log.error("Failed to send OTP email via Brevo to {}: {}", to, e.getMessage(), e);
            throw new EmailSendException(e);
        }
    }

    private static String json(String v) {
        StringBuilder sb = new StringBuilder("\"");
        for (char c : v.toCharArray()) {
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> {
                    if (c < 0x20) sb.append(String.format("\\u%04x", (int) c));
                    else sb.append(c);
                }
            }
        }
        return sb.append("\"").toString();
    }

    public void sendOtpEmail(String to, String otpCode, OtpPurpose purpose) {
        if (logOnly) {
            log.warn("MAIL_LOG_ONLY: OTP for {} ({}) is {}", to, purpose, otpCode);
            return;
        }
        if (brevoApiKey != null && !brevoApiKey.isBlank()) {
            sendViaBrevo(to, purpose.subject(), buildHtml(otpCode, purpose));
            return;
        }
        try {
            MimeMessage message = mailSender.createMimeMessage();
            MimeMessageHelper helper = new MimeMessageHelper(message, false, "UTF-8");

            helper.setTo(to);
            helper.setFrom(fromAddress);
            helper.setSubject(purpose.subject());
            helper.setText(buildHtml(otpCode, purpose), true);

            mailSender.send(message);
        } catch (MessagingException | MailException e) {
            log.error("Failed to send OTP email to {}: {}", to, e.getMessage(), e);
            throw new EmailSendException(e);
        }
    }

    private String buildHtml(String otpCode, OtpPurpose purpose) {
        return """
                <div style="font-family: Arial, sans-serif; max-width: 480px; margin: 0 auto;">
                  <h2 style="color: #1a1a1a;">%s</h2>
                  <p style="color: #444; font-size: 15px;">
                    Use the code below to continue. It expires in 5 minutes.
                  </p>
                  <div style="font-size: 32px; font-weight: bold; letter-spacing: 8px;
                              background: #f4f4f5; padding: 16px 24px; border-radius: 8px;
                              text-align: center; margin: 24px 0;">
                    %s
                  </div>
                  <p style="color: #888; font-size: 13px;">
                    If you didn't request this, you can safely ignore this email.
                  </p>
                </div>
                """.formatted(purpose.heading(), otpCode);
    }
}
