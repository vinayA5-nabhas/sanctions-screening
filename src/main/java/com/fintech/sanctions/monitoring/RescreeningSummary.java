package com.fintech.sanctions.monitoring;

/**
 * Summary returned after running diff-scoped ongoing re-screening for a specific snapshot.
 *
 * @param snapshotId           target snapshot whose {@code ADDED}/{@code CHANGED} diffs were evaluated
 * @param changedUidsEvaluated number of {@code ADDED} + {@code CHANGED} OFAC UIDs in the diff
 * @param customersEvaluated   number of active monitored customers re-screened
 * @param alertsCreated        number of new {@code OPEN} alerts inserted (deduplicated per snapshot/customer/UID)
 */
public record RescreeningSummary(
        long snapshotId,
        int changedUidsEvaluated,
        int customersEvaluated,
        int alertsCreated
) {
}
