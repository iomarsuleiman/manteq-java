import io.wareed.manteq.ManteqClient;
import io.wareed.manteq.ManteqWebhooks;

public final class SubscriptionAndWebhook {
    public static void main(String[] args) throws Exception {
        ManteqClient client = new ManteqClient(System.getenv("MANTEQ_API_KEY"));
        String body = "{\"mode\":\"subscription\",\"amount\":19900,\"currency\":\"EGP\",\"description\":\"Pro monthly\",\"recurring\":{\"interval\":\"month\",\"interval_count\":1}}";
        // Pass a durable caller-owned idempotency key for financial mutations (e.g. refunds, credits, checkouts).
        client.postCheckouts(body, "checkout-pro-monthly-1", null);
        System.out.println("Checkout created successfully.");
        boolean ok = ManteqWebhooks.verify("{\"type\":\"subscription.activated\"}", "msg_1", String.valueOf(System.currentTimeMillis() / 1000), "v1,sig", System.getenv("MANTEQ_WEBHOOK_SECRET"));
        System.out.println("Webhook valid: " + ok);
    }
}
