package id.fatarc.portfolio.payflowreliability.review;

import id.fatarc.portfolio.payflowreliability.idempotency.IdempotencyFilter;
import id.fatarc.portfolio.payflowreliability.review.dto.ReviewCaseView;
import id.fatarc.portfolio.payflowreliability.review.dto.ReviewNoteRequest;
import id.fatarc.portfolio.payflowreliability.security.Caller;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.UUID;

/**
 * Asks for a payment to be reversed, for API clients that may propose but never decide: the external operations agent
 * (ADR 031), or an operator scripting it. The answer is the review case now awaiting approval; nothing moves until a
 * different operator calls {@code POST /api/review-cases/{id}/approve}.
 */
@RestController
public class ReversalRequestController {
    private final ReviewWorkflowService reviewWorkflowService;

    public ReversalRequestController(ReviewWorkflowService reviewWorkflowService) {
        this.reviewWorkflowService = reviewWorkflowService;
    }

    /**
     * 202 with the case awaiting approval. The {@code Idempotency-Key} header is required: a retry with the same key
     * replays this answer instead of proposing again. 409 REVERSAL_ALREADY_PROPOSED when a reversal already waits for
     * approval; 422 REVERSAL_NOT_APPLICABLE when the payment is not held, or nothing was captured to reverse.
     */
    @PostMapping("/api/payment-intents/{paymentIntentId}/reversal-requests")
    public ResponseEntity<ReviewCaseView> requestReversal(@PathVariable UUID paymentIntentId,
                                                          @RequestHeader(IdempotencyFilter.HEADER) String idempotencyKey,
                                                          @Valid @RequestBody ReviewNoteRequest request, Caller caller) {
        return ResponseEntity.status(HttpStatus.ACCEPTED)
                .body(reviewWorkflowService.requestReversal(paymentIntentId, request.note(), idempotencyKey, caller));
    }
}
