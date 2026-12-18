package id.fatarc.portfolio.payflowreliability.notification;

import id.fatarc.portfolio.payflowreliability.common.Text;
import jakarta.persistence.*;

import java.net.URI;
import java.time.Instant;
import java.util.UUID;

/**
 * One delivery attempt of a merchant event and what the shop's endpoint did with it. Written in the transaction that
 * records the attempt's outcome on the event, so the history and the event's latest status always agree.
 *
 * <p>{@code destination} is the scheme, host and port only: shops sometimes put a token in the path or query.
 */
@Entity
@Table(name = "merchant_webhook_attempts")
public class MerchantWebhookAttempt {
    @Id
    private UUID id;

    @Column(nullable = false)
    private UUID eventId;

    @Column(nullable = false)
    private String merchantId;

    @Column(nullable = false)
    private UUID paymentIntentId;

    /** Counts from 1 within one delivery round; a redelivery starts a new round at 1. */
    @Column(nullable = false)
    private int attemptNumber;

    @Column(nullable = false, length = 300)
    private String destination;

    @Column(nullable = false)
    private boolean succeeded;

    private Integer statusCode;

    @Column(length = 1000)
    private String error;

    @Column(name = "duration_ms", nullable = false)
    private long durationMillis;

    /** The event's status once this attempt was recorded: PENDING (will retry), DELIVERED or FAILED (gave up). */
    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    private MerchantEvent.Status eventStatus;

    @Column(nullable = false)
    private Instant attemptedAt;

    protected MerchantWebhookAttempt() {
    }

    MerchantWebhookAttempt(MerchantEvent event, int attemptNumber, String url, Integer statusCode, String error,
                           long durationMillis, Instant attemptedAt) {
        this.id = UUID.randomUUID();
        this.eventId = event.getId();
        this.merchantId = event.getMerchantId();
        this.paymentIntentId = event.getPaymentIntentId();
        this.attemptNumber = attemptNumber;
        this.destination = Text.fit(destinationOf(url), 300);
        this.succeeded = statusCode != null && statusCode >= 200 && statusCode < 300;
        this.statusCode = statusCode;
        this.error = Text.fit(error, 1000);
        this.durationMillis = durationMillis;
        this.eventStatus = event.getStatus();
        this.attemptedAt = attemptedAt;
    }

    /** {@code https://shop.example:8443} from {@code https://shop.example:8443/hooks?token=...}; the raw text if unparseable. */
    static String destinationOf(String url) {
        try {
            URI uri = URI.create(url);
            if (uri.getHost() == null) {
                return "(unparseable URL)";
            }
            return uri.getScheme() + "://" + uri.getHost() + (uri.getPort() == -1 ? "" : ":" + uri.getPort());
        } catch (IllegalArgumentException ex) {
            return "(unparseable URL)";
        }
    }

    public UUID getId() { return id; }
    public UUID getEventId() { return eventId; }
    public String getMerchantId() { return merchantId; }
    public UUID getPaymentIntentId() { return paymentIntentId; }
    public int getAttemptNumber() { return attemptNumber; }
    public String getDestination() { return destination; }
    public boolean isSucceeded() { return succeeded; }
    public Integer getStatusCode() { return statusCode; }
    public String getError() { return error; }
    public long getDurationMillis() { return durationMillis; }
    public MerchantEvent.Status getEventStatus() { return eventStatus; }
    public Instant getAttemptedAt() { return attemptedAt; }
}
