package id.fatarc.portfolio.payflowreliability.security;

public enum Role {
    /** A merchant integration, limited to its own payments and refunds. */
    MERCHANT,
    /** A named operations person: review queue, settlement, reconciliation, merchant onboarding. */
    OPERATOR,
    /**
     * An external operations agent (a program, not a person): reads what operators read for investigations, and may
     * only propose a reversal, which an operator approves or rejects (ADR 031). It can never approve anything.
     */
    AGENT,
    /** An internal job or the payment provider; never authenticated over the API. */
    SYSTEM
}
