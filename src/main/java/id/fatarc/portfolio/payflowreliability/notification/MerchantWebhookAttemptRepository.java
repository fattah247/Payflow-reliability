package id.fatarc.portfolio.payflowreliability.notification;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.JpaSpecificationExecutor;

import java.util.List;
import java.util.UUID;

public interface MerchantWebhookAttemptRepository extends JpaRepository<MerchantWebhookAttempt, UUID>,
        JpaSpecificationExecutor<MerchantWebhookAttempt> {
    List<MerchantWebhookAttempt> findByEventIdOrderByAttemptedAtAsc(UUID eventId);
}
