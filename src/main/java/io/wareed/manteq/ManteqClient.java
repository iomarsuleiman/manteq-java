package io.wareed.manteq;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

public final class ManteqClient {
    public static final String SDK_NAME = "manteq-java";
    public static final String SDK_VERSION = "0.1.0";
    public static final String API_VERSION = "2026-11-23";
    public static final String DEFAULT_BASE_URL = "https://manteq.wareed.io";
    public static final int MAX_RESPONSE_BYTES = 10 * 1024 * 1024;
    private static final long MAX_RETRY_WAIT_MS = 30_000L;

    private final String apiKey;
    private final String baseUrl;
    private final String apiVersion;
    private final int maxRetries;
    private final HttpClient httpClient;

    public ManteqClient(String apiKey) {
        this(apiKey, DEFAULT_BASE_URL, API_VERSION, Duration.ofSeconds(30), 2);
    }

    public ManteqClient(String apiKey, String baseUrl, String apiVersion, Duration timeout, int maxRetries) {
        if (apiKey == null || apiKey.isBlank()) throw new IllegalArgumentException("Manteq SDK requires an apiKey");
        this.apiKey = apiKey;
        this.baseUrl = validateBaseUrl(baseUrl);
        this.apiVersion = apiVersion;
        this.maxRetries = Math.max(0, Math.min(3, maxRetries));
        this.httpClient = HttpClient.newBuilder().connectTimeout(timeout).followRedirects(HttpClient.Redirect.NEVER).build();
    }

    private static String validateBaseUrl(String raw) {
        URI u = URI.create(raw.trim());
        String scheme = u.getScheme() == null ? "" : u.getScheme().toLowerCase();
        String host = u.getHost() == null ? "" : u.getHost().toLowerCase();
        if ((!"https".equals(scheme) && !"http".equals(scheme)) || host.isEmpty()) {
            throw new IllegalArgumentException("baseUrl must be a valid https URL");
        }
        if (u.getUserInfo() != null || u.getRawQuery() != null || u.getRawFragment() != null) {
            throw new IllegalArgumentException("baseUrl must not contain credentials, query, or fragment");
        }
        if ("http".equals(scheme) && !"localhost".equals(host) && !"127.0.0.1".equals(host) && !"::1".equals(host) && !"[::1]".equals(host)) {
            throw new IllegalArgumentException("baseUrl must use https outside localhost");
        }
        return raw.trim().replaceAll("/+$", "");
    }

    private static String encode(String value) {
        if (value == null || value.isEmpty() || ".".equals(value) || "..".equals(value)) {
            throw new IllegalArgumentException("Invalid path parameter");
        }
        return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
    }

    private static String encodeQuery(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    private static String withQuery(String path, Map<String, String> query) {
        if (query == null || query.isEmpty()) return path;
        String qs = query.entrySet().stream()
            .filter(e -> e.getValue() != null && !e.getValue().isEmpty())
            .map(e -> encodeQuery(e.getKey()) + "=" + encodeQuery(e.getValue()))
            .collect(Collectors.joining("&"));
        return qs.isEmpty() ? path : path + "?" + qs;
    }

    private static Long parseRetryAfterMs(Optional<String> header) {
        if (header.isEmpty()) return null;
        String raw = header.get().trim();
        if (raw.isEmpty()) return null;
        if (raw.matches("^[0-9]+$")) {
            try {
                return Long.parseLong(raw) * 1000L;
            } catch (NumberFormatException ignored) {
                return null;
            }
        }
        try {
            Instant target = ZonedDateTime.parse(raw, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant();
            return Math.max(0L, Duration.between(Instant.now(), target).toMillis());
        } catch (Exception ignored) {
            return null;
        }
    }

    private static String readBounded(InputStream in, int status) throws IOException {
        try (InputStream stream = in) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int total = 0;
            int n;
            while ((n = stream.read(buf)) != -1) {
                total += n;
                if (total > MAX_RESPONSE_BYTES) {
                    throw new ManteqApiException(status > 0 ? status : 502, "response_too_large", "Manteq API response exceeded " + MAX_RESPONSE_BYTES + " bytes");
                }
                out.write(buf, 0, n);
            }
            return out.toString(StandardCharsets.UTF_8);
        }
    }

    private static String extractErrorField(String body, String field) {
        if (body == null || body.isEmpty()) return null;
        int errIdx = body.indexOf("\"error\"");
        if (errIdx < 0) return null;
        String sub = body.substring(errIdx, Math.min(body.length(), errIdx + 4096));
        Pattern p = Pattern.compile("\"" + Pattern.quote(field) + "\"\\s*:\\s*\"((?:\\\\.|[^\"\\\\])*)\"");
        Matcher m = p.matcher(sub);
        if (!m.find()) return null;
        return m.group(1).replace("\\\"", "\"").replace("\\\\", "\\");
    }

    public String request(String method, String path, String jsonBody, String idempotencyKey, String organizationId) throws IOException, InterruptedException {
        String idem = "POST".equals(method) ? (idempotencyKey != null && !idempotencyKey.isEmpty() ? idempotencyKey : UUID.randomUUID().toString()) : null;
        for (int attempt = 0; attempt <= maxRetries; attempt++) {
            HttpRequest.Builder builder = HttpRequest.newBuilder()
                .uri(URI.create(baseUrl + "/api/v1" + path))
                .timeout(Duration.ofSeconds(30))
                .header("Authorization", "Bearer " + apiKey)
                .header("Manteq-Version", apiVersion)
                .header("Manteq-SDK", SDK_NAME + "/" + SDK_VERSION)
                .header("Accept", "application/json");
            if (organizationId != null && !organizationId.isEmpty()) {
                builder.header("Manteq-Organization-Id", organizationId);
            }
            if ("POST".equals(method)) {
                builder.header("Content-Type", "application/json");
                builder.header("Idempotency-Key", idem);
                builder.POST(HttpRequest.BodyPublishers.ofString(jsonBody != null ? jsonBody : "{}"));
            } else if ("DELETE".equals(method)) {
                builder.DELETE();
            } else {
                builder.GET();
            }
            HttpResponse<InputStream> response = httpClient.send(builder.build(), HttpResponse.BodyHandlers.ofInputStream());
            int status = response.statusCode();
            Long retryAfterMs = parseRetryAfterMs(response.headers().firstValue("retry-after"));
            if ((status == 429 || status >= 500) && attempt < maxRetries && (retryAfterMs == null || retryAfterMs <= MAX_RETRY_WAIT_MS)) {
                try (InputStream ignored = response.body()) {
                }
                long waitMs = retryAfterMs != null ? retryAfterMs : (150L << attempt);
                Thread.sleep(waitMs);
                continue;
            }
            if (status >= 300 && status < 400) {
                try (InputStream ignored = response.body()) {
                }
                throw new ManteqApiException(status, "redirect_not_allowed", "Unexpected redirect (" + status + ")");
            }
            String body = readBounded(response.body(), status);
            if (status >= 400) {
                String code = extractErrorField(body, "code");
                String message = extractErrorField(body, "message");
                String param = extractErrorField(body, "param");
                String requestId = extractErrorField(body, "request_id");
                Long retryAfterSeconds = retryAfterMs != null ? (retryAfterMs + 999L) / 1000L : null;
                throw new ManteqApiException(
                    status,
                    code != null && !code.isEmpty() ? code : "api_error",
                    message != null && !message.isEmpty() ? message : "Manteq API error (" + status + ")",
                    param,
                    requestId,
                    retryAfterSeconds
                );
            }
            if (status != 204) {
                String trimmed = body.trim();
                if (trimmed.isEmpty() || (!trimmed.startsWith("{") && !trimmed.startsWith("["))) {
                    throw new ManteqApiException(status, "invalid_response", "Manteq API returned invalid JSON");
                }
            }
            return body;
        }
        throw new ManteqApiException(500, "api_error", "Manteq API request exhausted retries");
    }

    public String postCheckouts(String jsonBody, String idempotencyKey, String organizationId) throws IOException, InterruptedException {
        return request("POST", "/checkouts", jsonBody, idempotencyKey, organizationId);
    }

    public String getCheckoutsById(String id, String idempotencyKey, String organizationId) throws IOException, InterruptedException {
        return request("GET", "/checkouts/" + encode(id), null, idempotencyKey, organizationId);
    }

    public String postCheckoutsByIdPay(String id, String jsonBody, String idempotencyKey, String organizationId) throws IOException, InterruptedException {
        return request("POST", "/checkouts/" + encode(id) + "/pay", jsonBody, idempotencyKey, organizationId);
    }

    public String getProducts(String idempotencyKey, String organizationId) throws IOException, InterruptedException {
        return request("GET", "/products", null, idempotencyKey, organizationId);
    }

    public String postProducts(String jsonBody, String idempotencyKey, String organizationId) throws IOException, InterruptedException {
        return request("POST", "/products", jsonBody, idempotencyKey, organizationId);
    }

    public String getProductsById(String id, String idempotencyKey, String organizationId) throws IOException, InterruptedException {
        return request("GET", "/products/" + encode(id), null, idempotencyKey, organizationId);
    }

    public String getCoupons(String idempotencyKey, String organizationId) throws IOException, InterruptedException {
        return request("GET", "/coupons", null, idempotencyKey, organizationId);
    }

    public String postCoupons(String jsonBody, String idempotencyKey, String organizationId) throws IOException, InterruptedException {
        return request("POST", "/coupons", jsonBody, idempotencyKey, organizationId);
    }

    public String getMeters(String idempotencyKey, String organizationId) throws IOException, InterruptedException {
        return request("GET", "/meters", null, idempotencyKey, organizationId);
    }

    public String postMeters(String jsonBody, String idempotencyKey, String organizationId) throws IOException, InterruptedException {
        return request("POST", "/meters", jsonBody, idempotencyKey, organizationId);
    }

    public String postMeterEvents(String jsonBody, String idempotencyKey, String organizationId) throws IOException, InterruptedException {
        return request("POST", "/meter-events", jsonBody, idempotencyKey, organizationId);
    }

    public String getPricingTablesById(String id, String idempotencyKey, String organizationId) throws IOException, InterruptedException {
        return request("GET", "/pricing-tables/" + encode(id), null, idempotencyKey, organizationId);
    }

    public String getOrders(Map<String, String> query, String idempotencyKey, String organizationId) throws IOException, InterruptedException {
        return request("GET", withQuery("/orders", query), null, idempotencyKey, organizationId);
    }

    public String getOrdersById(String id, String idempotencyKey, String organizationId) throws IOException, InterruptedException {
        return request("GET", "/orders/" + encode(id), null, idempotencyKey, organizationId);
    }

    public String getOrdersByIdRefunds(String id, String idempotencyKey, String organizationId) throws IOException, InterruptedException {
        return request("GET", "/orders/" + encode(id) + "/refunds", null, idempotencyKey, organizationId);
    }

    public String postOrdersByIdRefunds(String id, String jsonBody, String idempotencyKey, String organizationId) throws IOException, InterruptedException {
        return request("POST", "/orders/" + encode(id) + "/refunds", jsonBody, idempotencyKey, organizationId);
    }

    public String postCustomerPortalSessions(String jsonBody, String idempotencyKey, String organizationId) throws IOException, InterruptedException {
        return request("POST", "/customer-portal-sessions", jsonBody, idempotencyKey, organizationId);
    }

    public String postCustomers(String jsonBody, String idempotencyKey, String organizationId) throws IOException, InterruptedException {
        return request("POST", "/customers", jsonBody, idempotencyKey, organizationId);
    }

    public String getCustomersById(String id, String idempotencyKey, String organizationId) throws IOException, InterruptedException {
        return request("GET", "/customers/" + encode(id), null, idempotencyKey, organizationId);
    }

    public String postCustomersById(String id, String jsonBody, String idempotencyKey, String organizationId) throws IOException, InterruptedException {
        return request("POST", "/customers/" + encode(id), jsonBody, idempotencyKey, organizationId);
    }

    public String deleteCustomersById(String id, String idempotencyKey, String organizationId) throws IOException, InterruptedException {
        return request("DELETE", "/customers/" + encode(id), null, idempotencyKey, organizationId);
    }

    public String getCustomersByIdCredits(String id, String idempotencyKey, String organizationId) throws IOException, InterruptedException {
        return request("GET", "/customers/" + encode(id) + "/credits", null, idempotencyKey, organizationId);
    }

    public String postCustomersByIdCredits(String id, String jsonBody, String idempotencyKey, String organizationId) throws IOException, InterruptedException {
        return request("POST", "/customers/" + encode(id) + "/credits", jsonBody, idempotencyKey, organizationId);
    }

    public String getCustomersByIdUnitCredits(String id, String idempotencyKey, String organizationId) throws IOException, InterruptedException {
        return request("GET", "/customers/" + encode(id) + "/unit-credits", null, idempotencyKey, organizationId);
    }

    public String postCustomersByIdUnitCredits(String id, String jsonBody, String idempotencyKey, String organizationId) throws IOException, InterruptedException {
        return request("POST", "/customers/" + encode(id) + "/unit-credits", jsonBody, idempotencyKey, organizationId);
    }

    public String getCustomersByIdEntitlements(String id, String idempotencyKey, String organizationId) throws IOException, InterruptedException {
        return request("GET", "/customers/" + encode(id) + "/entitlements", null, idempotencyKey, organizationId);
    }

    public String getEmbedOrigins(String idempotencyKey, String organizationId) throws IOException, InterruptedException {
        return request("GET", "/embed/origins", null, idempotencyKey, organizationId);
    }

    public String postEmbedOrigins(String jsonBody, String idempotencyKey, String organizationId) throws IOException, InterruptedException {
        return request("POST", "/embed/origins", jsonBody, idempotencyKey, organizationId);
    }

    public String postEmbedOriginsByIdVerify(String id, String jsonBody, String idempotencyKey, String organizationId) throws IOException, InterruptedException {
        return request("POST", "/embed/origins/" + encode(id) + "/verify", jsonBody, idempotencyKey, organizationId);
    }

    public String postEmbedOriginsByIdRevoke(String id, String jsonBody, String idempotencyKey, String organizationId) throws IOException, InterruptedException {
        return request("POST", "/embed/origins/" + encode(id) + "/revoke", jsonBody, idempotencyKey, organizationId);
    }

    public String postCheckoutsByIdEmbedSession(String id, String jsonBody, String idempotencyKey, String organizationId) throws IOException, InterruptedException {
        return request("POST", "/checkouts/" + encode(id) + "/embed-session", jsonBody, idempotencyKey, organizationId);
    }

    public String getEvents(Map<String, String> query, String idempotencyKey, String organizationId) throws IOException, InterruptedException {
        return request("GET", withQuery("/events", query), null, idempotencyKey, organizationId);
    }

    public String getEventsById(String id, String idempotencyKey, String organizationId) throws IOException, InterruptedException {
        return request("GET", "/events/" + encode(id), null, idempotencyKey, organizationId);
    }

    public String postEventsByIdRedeliver(String id, String jsonBody, String idempotencyKey, String organizationId) throws IOException, InterruptedException {
        return request("POST", "/events/" + encode(id) + "/redeliver", jsonBody, idempotencyKey, organizationId);
    }

    public String getEventsSchema(String idempotencyKey, String organizationId) throws IOException, InterruptedException {
        return request("GET", "/events/schema", null, idempotencyKey, organizationId);
    }

    public String getLicenses(Map<String, String> query, String idempotencyKey, String organizationId) throws IOException, InterruptedException {
        return request("GET", withQuery("/licenses", query), null, idempotencyKey, organizationId);
    }

    public String getLicensesById(String id, String idempotencyKey, String organizationId) throws IOException, InterruptedException {
        return request("GET", "/licenses/" + encode(id), null, idempotencyKey, organizationId);
    }

    public String postLicensesByIdRevoke(String id, String jsonBody, String idempotencyKey, String organizationId) throws IOException, InterruptedException {
        return request("POST", "/licenses/" + encode(id) + "/revoke", jsonBody, idempotencyKey, organizationId);
    }

    public String postLicensesByIdRestore(String id, String jsonBody, String idempotencyKey, String organizationId) throws IOException, InterruptedException {
        return request("POST", "/licenses/" + encode(id) + "/restore", jsonBody, idempotencyKey, organizationId);
    }

    public String postLicensesValidate(String jsonBody, String idempotencyKey, String organizationId) throws IOException, InterruptedException {
        return request("POST", "/licenses/validate", jsonBody, idempotencyKey, organizationId);
    }

    public String postLicensesActivate(String jsonBody, String idempotencyKey, String organizationId) throws IOException, InterruptedException {
        return request("POST", "/licenses/activate", jsonBody, idempotencyKey, organizationId);
    }

    public String postLicensesDeactivate(String jsonBody, String idempotencyKey, String organizationId) throws IOException, InterruptedException {
        return request("POST", "/licenses/deactivate", jsonBody, idempotencyKey, organizationId);
    }

    public String getFeatures(String idempotencyKey, String organizationId) throws IOException, InterruptedException {
        return request("GET", "/features", null, idempotencyKey, organizationId);
    }

    public String postFeatures(String jsonBody, String idempotencyKey, String organizationId) throws IOException, InterruptedException {
        return request("POST", "/features", jsonBody, idempotencyKey, organizationId);
    }

    public String postEntitlementsCheck(String jsonBody, String idempotencyKey, String organizationId) throws IOException, InterruptedException {
        return request("POST", "/entitlements/check", jsonBody, idempotencyKey, organizationId);
    }

    public String postEntitlementsOverrides(String jsonBody, String idempotencyKey, String organizationId) throws IOException, InterruptedException {
        return request("POST", "/entitlements/overrides", jsonBody, idempotencyKey, organizationId);
    }

    public String getSubscriptions(Map<String, String> query, String idempotencyKey, String organizationId) throws IOException, InterruptedException {
        return request("GET", withQuery("/subscriptions", query), null, idempotencyKey, organizationId);
    }

    public String getSubscriptionsById(String id, String idempotencyKey, String organizationId) throws IOException, InterruptedException {
        return request("GET", "/subscriptions/" + encode(id), null, idempotencyKey, organizationId);
    }

    public String postSubscriptionsByIdCancel(String id, String jsonBody, String idempotencyKey, String organizationId) throws IOException, InterruptedException {
        return request("POST", "/subscriptions/" + encode(id) + "/cancel", jsonBody, idempotencyKey, organizationId);
    }

    public String postSubscriptionsByIdResume(String id, String jsonBody, String idempotencyKey, String organizationId) throws IOException, InterruptedException {
        return request("POST", "/subscriptions/" + encode(id) + "/resume", jsonBody, idempotencyKey, organizationId);
    }

    public String postSubscriptionsByIdPause(String id, String jsonBody, String idempotencyKey, String organizationId) throws IOException, InterruptedException {
        return request("POST", "/subscriptions/" + encode(id) + "/pause", jsonBody, idempotencyKey, organizationId);
    }

    public String postSubscriptionsByIdUnpause(String id, String jsonBody, String idempotencyKey, String organizationId) throws IOException, InterruptedException {
        return request("POST", "/subscriptions/" + encode(id) + "/unpause", jsonBody, idempotencyKey, organizationId);
    }

    public String postSubscriptionsByIdChangePreview(String id, String jsonBody, String idempotencyKey, String organizationId) throws IOException, InterruptedException {
        return request("POST", "/subscriptions/" + encode(id) + "/change-preview", jsonBody, idempotencyKey, organizationId);
    }

    public String postSubscriptionsByIdChange(String id, String jsonBody, String idempotencyKey, String organizationId) throws IOException, InterruptedException {
        return request("POST", "/subscriptions/" + encode(id) + "/change", jsonBody, idempotencyKey, organizationId);
    }

    public String postSubscriptionsByIdPaymentMethodUpdateSession(String id, String jsonBody, String idempotencyKey, String organizationId) throws IOException, InterruptedException {
        return request("POST", "/subscriptions/" + encode(id) + "/payment-method-update-session", jsonBody, idempotencyKey, organizationId);
    }

    public String getSubscriptionsByIdInvoices(String id, String idempotencyKey, String organizationId) throws IOException, InterruptedException {
        return request("GET", "/subscriptions/" + encode(id) + "/invoices", null, idempotencyKey, organizationId);
    }

    public String getSubscriptionsByIdSeats(String id, Map<String, String> query, String idempotencyKey, String organizationId) throws IOException, InterruptedException {
        return request("GET", withQuery("/subscriptions/" + encode(id) + "/seats", query), null, idempotencyKey, organizationId);
    }

    public String postSubscriptionsByIdSeats(String id, String jsonBody, String idempotencyKey, String organizationId) throws IOException, InterruptedException {
        return request("POST", "/subscriptions/" + encode(id) + "/seats", jsonBody, idempotencyKey, organizationId);
    }

    public String deleteSubscriptionsByIdSeatsBySeatId(String id, String seatId, String idempotencyKey, String organizationId) throws IOException, InterruptedException {
        return request("DELETE", "/subscriptions/" + encode(id) + "/seats/" + encode(seatId), null, idempotencyKey, organizationId);
    }

    public String getInvoicesById(String id, String idempotencyKey, String organizationId) throws IOException, InterruptedException {
        return request("GET", "/invoices/" + encode(id), null, idempotencyKey, organizationId);
    }

    public String getOrganizations(Map<String, String> query, String idempotencyKey, String organizationId) throws IOException, InterruptedException {
        return request("GET", withQuery("/organizations", query), null, idempotencyKey, organizationId);
    }

    public String postOrganizations(String jsonBody, String idempotencyKey, String organizationId) throws IOException, InterruptedException {
        return request("POST", "/organizations", jsonBody, idempotencyKey, organizationId);
    }

    public String getOrganizationsById(String id, String idempotencyKey, String organizationId) throws IOException, InterruptedException {
        return request("GET", "/organizations/" + encode(id), null, idempotencyKey, organizationId);
    }

    public String postOrganizationsByIdClaimLink(String id, String jsonBody, String idempotencyKey, String organizationId) throws IOException, InterruptedException {
        return request("POST", "/organizations/" + encode(id) + "/claim-link", jsonBody, idempotencyKey, organizationId);
    }

    public String postOnboardingSessions(String jsonBody, String idempotencyKey, String organizationId) throws IOException, InterruptedException {
        return request("POST", "/onboarding-sessions", jsonBody, idempotencyKey, organizationId);
    }

    public String getVerification(String idempotencyKey, String organizationId) throws IOException, InterruptedException {
        return request("GET", "/verification", null, idempotencyKey, organizationId);
    }

    public String postVerificationProfile(String jsonBody, String idempotencyKey, String organizationId) throws IOException, InterruptedException {
        return request("POST", "/verification/profile", jsonBody, idempotencyKey, organizationId);
    }

    public String getPayouts(String idempotencyKey, String organizationId) throws IOException, InterruptedException {
        return request("GET", "/payouts", null, idempotencyKey, organizationId);
    }

    public String getPayoutAccount(String idempotencyKey, String organizationId) throws IOException, InterruptedException {
        return request("GET", "/payout-account", null, idempotencyKey, organizationId);
    }

    public String getLegal(String idempotencyKey, String organizationId) throws IOException, InterruptedException {
        return request("GET", "/legal", null, idempotencyKey, organizationId);
    }

    public String getVersions(String idempotencyKey, String organizationId) throws IOException, InterruptedException {
        return request("GET", "/versions", null, idempotencyKey, organizationId);
    }
}
