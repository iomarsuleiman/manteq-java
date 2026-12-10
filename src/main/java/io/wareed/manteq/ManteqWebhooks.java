package io.wareed.manteq;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.Base64;

public final class ManteqWebhooks {
    private ManteqWebhooks() {}

    public static boolean verify(String rawBody, String webhookId, String timestamp, String signatureHeader, String secret) {
        return verify(rawBody, webhookId, timestamp, signatureHeader, secret, Instant.now().getEpochSecond(), 300L);
    }

    public static boolean verify(String rawBody, String webhookId, String timestamp, String signatureHeader, String secret, long nowEpochSeconds) {
        return verify(rawBody, webhookId, timestamp, signatureHeader, secret, nowEpochSeconds, 300L);
    }

    public static boolean verify(String rawBody, String webhookId, String timestamp, String signatureHeader, String secret, long nowEpochSeconds, long toleranceSeconds) {
        if (toleranceSeconds <= 0L || rawBody == null || webhookId == null || timestamp == null || signatureHeader == null || secret == null) return false;
        if (webhookId.isEmpty() || !timestamp.matches("^[0-9]{1,12}$") || signatureHeader.isEmpty() || secret.isEmpty()) return false;
        long ts;
        try {
            ts = Long.parseLong(timestamp);
        } catch (NumberFormatException e) {
            return false;
        }
        if (nowEpochSeconds - ts > toleranceSeconds || ts - nowEpochSeconds > toleranceSeconds) return false;
        try {
            String rawKey = secret.startsWith("whsec_") ? secret.substring(6) : secret;
            byte[] key = Base64.getDecoder().decode(rawKey);
            if (key.length == 0) return false;
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            byte[] digest = mac.doFinal((webhookId + "." + timestamp + "." + rawBody).getBytes(StandardCharsets.UTF_8));
            byte[] expected = Base64.getEncoder().encodeToString(digest).getBytes(StandardCharsets.UTF_8);
            String[] parts = signatureHeader.trim().split("\\s+");
            int limit = Math.min(parts.length, 20);
            for (int i = 0; i < limit; i++) {
                String[] pieces = parts[i].split(",", -1);
                if (pieces.length == 2 && "v1".equals(pieces[0]) && !pieces[1].isEmpty()) {
                    if (MessageDigest.isEqual(expected, pieces[1].getBytes(StandardCharsets.UTF_8))) return true;
                }
            }
            return false;
        } catch (Exception e) {
            return false;
        }
    }
}
