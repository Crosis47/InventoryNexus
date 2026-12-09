package org.mvplugins.multiverse.inventories.profile.bulkedit;

import org.jetbrains.annotations.ApiStatus;

import java.util.ArrayList;
import java.util.List;

@ApiStatus.Experimental
public final class BulkEditResult {

    private final long startTime = System.nanoTime();
    private final List<TargetOutcome> outcomes = new ArrayList<>();
    private double timeTaken;

    BulkEditResult() { }

    public enum Status {
        STORED, REFRESHED, STORAGE_FAILED, REFRESH_FAILED, NOT_STARTED, INVALID_PROPERTY
    }

    public record TargetOutcome(Object target, Status status, String detail) {
        public TargetOutcome(Object target, Status status) {
            this(target, status, "");
        }
    }

    void addOutcome(TargetOutcome outcome) {
        outcomes.add(outcome);
    }

    BulkEditResult finish() {
        timeTaken = (double) (System.nanoTime() - startTime) / 1_000_000.0;
        return this;
    }

    public List<TargetOutcome> getOutcomes() {
        return List.copyOf(outcomes);
    }

    public int getCount(Status status) {
        return (int) outcomes.stream().filter(outcome -> outcome.status() == status).count();
    }

    public int getSuccessCount() {
        return getCount(Status.STORED) + getCount(Status.REFRESHED);
    }

    public int getFailureCount() {
        return outcomes.size() - getSuccessCount();
    }

    /**
     * In milliseconds
     *
     * @return Gets the time taken
     */
    public double getTimeTaken() {
        return timeTaken;
    }
}
