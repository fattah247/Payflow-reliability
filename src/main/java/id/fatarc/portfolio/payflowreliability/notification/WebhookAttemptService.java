package id.fatarc.portfolio.payflowreliability.notification;

import id.fatarc.portfolio.payflowreliability.common.Keyset;
import id.fatarc.portfolio.payflowreliability.common.PageCursor;
import id.fatarc.portfolio.payflowreliability.common.PageSlice;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.UUID;

/** Reads the delivery history of merchant events: what each attempt sent to, what came back, and how long it took. */
@Service
public class WebhookAttemptService {
    private final MerchantWebhookAttemptRepository attempts;

    public WebhookAttemptService(MerchantWebhookAttemptRepository attempts) {
        this.attempts = attempts;
    }

    /**
     * One page. Narrowed to an event, a payment, a merchant, failures or successes ({@code succeeded}), and/or a start
     * time ({@code from}, inclusive), it reads oldest first; without a filter, newest first.
     */
    @Transactional(readOnly = true)
    public PageSlice<MerchantWebhookAttempt> page(UUID eventId, UUID paymentIntentId, String merchantId, Boolean succeeded,
                                                  Instant from, PageCursor after, Integer limit) {
        Specification<MerchantWebhookAttempt> filter = Keyset.all();
        if (eventId != null) {
            filter = filter.and((root, query, cb) -> cb.equal(root.get("eventId"), eventId));
        }
        if (paymentIntentId != null) {
            filter = filter.and((root, query, cb) -> cb.equal(root.get("paymentIntentId"), paymentIntentId));
        }
        if (merchantId != null) {
            filter = filter.and((root, query, cb) -> cb.equal(root.get("merchantId"), merchantId));
        }
        if (succeeded != null) {
            filter = filter.and((root, query, cb) -> cb.equal(root.get("succeeded"), succeeded));
        }
        if (from != null) {
            filter = filter.and((root, query, cb) -> cb.greaterThanOrEqualTo(root.get("attemptedAt"), from));
        }
        boolean filtered = eventId != null || paymentIntentId != null || merchantId != null || succeeded != null || from != null;
        return Keyset.page(attempts, filter, "attemptedAt", filtered, after, limit,
                attempt -> new PageCursor(attempt.getAttemptedAt(), attempt.getId()));
    }
}
