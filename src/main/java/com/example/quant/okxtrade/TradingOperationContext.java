package com.example.quant.okxtrade;

public record TradingOperationContext(
        TradingOperationType operationType,
        String owner,
        String pendingOrderId,
        String tradePlanId,
        String positionDirection,
        @com.fasterxml.jackson.annotation.JsonIgnore Runnable submissionCheck
) {
    public TradingOperationContext {
        operationType = operationType == null ? TradingOperationType.OPEN_POSITION : operationType;
    }

    public TradingOperationContext(TradingOperationType operationType, String owner, String pendingOrderId,
                                   String tradePlanId, String positionDirection) {
        this(operationType, owner, pendingOrderId, tradePlanId, positionDirection, null);
    }

    public TradingOperationContext withDirection(String direction) {
        return new TradingOperationContext(operationType, owner, pendingOrderId, tradePlanId, direction, submissionCheck);
    }

    public TradingOperationContext withSubmissionCheck(Runnable check) {
        return new TradingOperationContext(operationType, owner, pendingOrderId, tradePlanId, positionDirection, check);
    }

    /** Only the synchronous pre-send check can establish that no request was submitted. */
    public void requireCurrent() {
        if (submissionCheck == null) return;
        try {
            submissionCheck.run();
        } catch (OrderNotSubmittedException blocked) {
            throw blocked;
        } catch (RuntimeException blocked) {
            throw new OrderNotSubmittedException("PRE_SUBMISSION_GUARD_FAILED: " + blocked.getMessage(), blocked);
        }
    }

    public static TradingOperationContext of(TradingOperationType operationType, String owner,
                                             String pendingOrderId, String tradePlanId) {
        return new TradingOperationContext(operationType, owner, pendingOrderId, tradePlanId, null);
    }
}
