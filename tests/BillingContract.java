// Runs the billing contract against a Manteq sandbox.
// javac -d target/contract $(find src/main/java tests -name '*.java') && java -cp target/contract BillingContract <base-url>

import io.wareed.manteq.Billing;
import io.wareed.manteq.Json;
import io.wareed.manteq.ManteqClient;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public final class BillingContract {
    private static Map<String, Object> seat(Billing.SeatSync s) {
        return new LinkedHashMap<>(Map.of("changed", s.changed(), "skipped", s.skipped()));
    }

    @SuppressWarnings("unchecked")
    public static void main(String[] args) throws Exception {
        ManteqClient m = new ManteqClient("mq_test_java", args[0], ManteqClient.API_VERSION, Duration.ofSeconds(30), 0);
        Billing billing = new Billing(m);
        Map<String, Object> pay = new LinkedHashMap<>(Map.of("customer_name", "Mona", "buyer_terms_accepted", true, "card_number", "4242424242424242"));
        Billing.Subject mona = new Billing.Subject("user", "java_user_1", "mona@example.com", "Mona");
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("before", billing.can(mona, "exports"));
        Map<String, Object> checkout = billing.checkout(mona, Map.of("price_id", "price_pro"));
        pay.put("customer_email", "mona@example.com");
        out.put("paid", Json.object(m.postCheckoutsByIdPay((String) checkout.get("id"), Json.write(pay), null, null)).get("status"));
        out.put("after", billing.can(mona, "exports"));
        out.put("customer", billing.ensureCustomer(mona));
        billing.recordUsage(mona, "api_calls", 2, "req_1");
        billing.recordUsage(mona, "api_calls", 2, "req_1");
        out.put("portal", billing.portal(mona, null).get("url"));
        out.put("renamed", billing.syncProfile(new Billing.Subject("user", "java_user_1", "mona@example.com", "Mona Adel")).get("name"));
        out.put("unknown_org_seat", seat(billing.syncSeat(new Billing.Subject("organization", "org_none", "o@example.com", null), "java_user_2", "add")));

        Billing.Subject acme = new Billing.Subject("organization", "java_org_1", "billing@acme.example", "Acme");
        Map<String, Object> team = billing.checkout(acme, Map.of("price_id", "price_team", "quantity", 1));
        pay.put("customer_email", acme.email());
        m.postCheckoutsByIdPay((String) team.get("id"), Json.write(pay), null, null);
        List<Object> statuses = new ArrayList<>();
        for (Object s : (List<Object>) billing.subscriptions(acme, null).get("data")) statuses.add(((Map<String, Object>) s).get("status"));
        out.put("team_subscriptions", statuses);
        out.put("seat_add", seat(billing.syncSeat(acme, "Java_User_2", "add")));
        out.put("seat_repeat", seat(billing.syncSeat(acme, "java_user_2", "add")));
        out.put("seat_remove", seat(billing.syncSeat(acme, "java_user_2", "remove")));
        System.out.println(Json.write(out));
    }
}
