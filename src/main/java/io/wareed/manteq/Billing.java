package io.wareed.manteq;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BiFunction;

/**
 * The provider-neutral billing contract shared by every Manteq SDK. Build a
 * {@link Subject} only from an identity your auth provider verified on the
 * server. Customers are keyed by the provider's stable id, never by email.
 */
public final class Billing {
    public record Subject(String kind, String id, String email, String name) {}

    public record SeatSync(List<String> changed, List<String> skipped) {}

    public static final BiFunction<String, String, String> DEFAULT_REFERENCE = (kind, id) -> "organization".equals(kind) ? "org:" + id : id;
    private static final Set<String> LIVE_STATUSES = Set.of("active", "trialing", "past_due");

    private final ManteqClient client;
    private final BiFunction<String, String, String> reference;

    public Billing(ManteqClient client) { this(client, DEFAULT_REFERENCE); }

    public Billing(ManteqClient client, BiFunction<String, String, String> reference) {
        this.client = client;
        this.reference = reference;
    }

    public String reference(Subject s) { return reference.apply(s.kind(), s.id()); }

    private static void check(Subject s) {
        boolean ok = s != null && ("user".equals(s.kind()) || "organization".equals(s.kind())) && s.id() != null && !s.id().isBlank() && s.email() != null && s.email().contains("@");
        if (!ok) throw new IllegalArgumentException("A billing subject needs a kind, a provider id and an email.");
    }

    private static Map<String, Object> map(Object... kv) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (int k = 0; k < kv.length; k += 2) m.put((String) kv[k], kv[k + 1]);
        return m;
    }

    public Map<String, Object> ensureCustomer(Subject s) throws IOException, InterruptedException {
        check(s);
        String ref = reference(s);
        return Json.object(client.postCustomers(Json.write(map("external_reference", ref, "email", s.email(), "name", s.name())), "customer:" + ref + ":" + s.email(), null));
    }

    /** Pushes a profile change from the auth provider, creating the customer if needed. */
    public Map<String, Object> syncProfile(Subject s) throws IOException, InterruptedException {
        check(s);
        try {
            return Json.object(client.postCustomersById(reference(s), Json.write(map("email", s.email(), "name", s.name())), null, null));
        } catch (ManteqApiException e) {
            if (e.getStatus() == 404) return ensureCustomer(s);
            throw e;
        }
    }

    /** Hosted checkout. Grant access from verified webhooks or {@link #can}, never the success redirect. */
    public Map<String, Object> checkout(Subject s, Map<String, Object> params) throws IOException, InterruptedException {
        Map<String, Object> customer = ensureCustomer(s);
        Map<String, Object> body = new LinkedHashMap<>(params);
        body.put("customer_email", customer.get("email"));
        body.put("customer_reference", reference(s));
        return Json.object(client.postCheckouts(Json.write(body), null, null));
    }

    public Map<String, Object> portal(Subject s, String returnUrl) throws IOException, InterruptedException {
        Map<String, Object> customer = ensureCustomer(s);
        Map<String, Object> body = map("customer_id", customer.get("id"));
        if (returnUrl != null) body.put("return_url", returnUrl);
        return Json.object(client.postCustomerPortalSessions(Json.write(body), null, null));
    }

    public Map<String, Object> subscriptions(Subject s, Integer limit) throws IOException, InterruptedException {
        Map<String, Object> customer = ensureCustomer(s);
        Map<String, String> query = new LinkedHashMap<>();
        query.put("customer_id", (String) customer.get("id"));
        if (limit != null) query.put("limit", limit.toString());
        return Json.object(client.getSubscriptions(query, null, null));
    }

    public Map<String, Object> entitlements(Subject s) throws IOException, InterruptedException {
        return Json.object(client.getCustomersByIdEntitlements(reference(s), null, null));
    }

    /** True only when Manteq confirms access. Errors and outages deny. */
    public boolean can(Subject s, String feature) {
        try {
            return Boolean.TRUE.equals(Json.object(client.postEntitlementsCheck(Json.write(map("customer_reference", reference(s), "feature", feature)), null, null)).get("allowed"));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        } catch (Exception e) {
            return false;
        }
    }

    /** Records usage once per event id. Reuse the same id on retries. */
    public Map<String, Object> recordUsage(Subject s, String meter, double quantity, String eventId) throws IOException, InterruptedException {
        Map<String, Object> customer = ensureCustomer(s);
        String scoped = customer.get("id") + ":" + eventId;
        Map<String, Object> event = map("meter", meter, "event_id", scoped, "customer_id", customer.get("id"), "quantity", quantity);
        return Json.object(client.postMeterEvents(Json.write(map("events", List.of(event))), "usage:" + scoped, null));
    }

    /**
     * Adds ("add") or releases ("remove") a member's seat on the organization's
     * live subscriptions that have seats. Safe to repeat. Pass the provider's member id.
     */
    @SuppressWarnings("unchecked")
    public SeatSync syncSeat(Subject organization, String member, String action) throws IOException, InterruptedException {
        if (member == null || member.isBlank()) throw new IllegalArgumentException("A seat needs the member's provider id.");
        if (!"add".equals(action) && !"remove".equals(action)) throw new IllegalArgumentException("action must be add or remove.");
        List<String> changed = new ArrayList<>();
        List<String> skipped = new ArrayList<>();
        Map<String, Object> customer;
        try {
            customer = Json.object(client.getCustomersById(reference(organization), null, null));
        } catch (ManteqApiException e) {
            if (e.getStatus() == 404) return new SeatSync(changed, skipped);
            throw e;
        }
        String who = member.strip().toLowerCase(java.util.Locale.ROOT); // the API stores assignees trimmed and lowercased
        Map<String, Object> subs = Json.object(client.getSubscriptions(Map.of("customer_id", (String) customer.get("id"), "limit", "100"), null, null));
        for (Object raw : (List<Object>) subs.getOrDefault("data", List.of())) {
            Map<String, Object> sub = (Map<String, Object>) raw;
            String id = (String) sub.get("id");
            if (!LIVE_STATUSES.contains(String.valueOf(sub.get("status")))) continue;
            Map<String, Object> seats;
            try {
                seats = Json.object(client.getSubscriptionsByIdSeats(id, Map.of("assignee", member), null, null));
            } catch (ManteqApiException e) {
                if (e.getStatus() == 400 || e.getStatus() == 404 || e.getStatus() == 409) {
                    skipped.add(id);
                    continue;
                }
                throw e;
            }
            Object limit = seats.get("limit");
            if (!(limit instanceof Number n) || n.doubleValue() == 0) {
                skipped.add(id);
                continue;
            }
            List<String> held = new ArrayList<>();
            for (Object o : (List<Object>) seats.getOrDefault("data", List.of())) {
                Map<String, Object> seat = (Map<String, Object>) o;
                if (who.equals(seat.get("assignee")) && seat.get("released_at") == null) held.add((String) seat.get("id"));
            }
            if ("add".equals(action) && held.isEmpty()) {
                client.postSubscriptionsByIdSeats(id, Json.write(map("assignee", member)), "seat:" + id + ":" + member + ":add", null);
                changed.add(id);
            }
            if ("remove".equals(action) && !held.isEmpty()) {
                for (String seatId : held) client.deleteSubscriptionsByIdSeatsBySeatId(id, seatId, null, null);
                changed.add(id);
            }
        }
        return new SeatSync(changed, skipped);
    }
}
