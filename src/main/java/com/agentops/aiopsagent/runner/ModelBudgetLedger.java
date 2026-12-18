package com.agentops.aiopsagent.runner;

import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.YearMonth;
import java.time.ZoneOffset;

/** Commits a worst-case charge before dispatch. Missing usage retains the reservation. */
@Repository
@Profile("api")
class ModelBudgetLedger {
    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final String period;
    private final long limit;

    ModelBudgetLedger(JdbcTemplate jdbc, TransactionTemplate tx, Environment env) {
        this.jdbc = jdbc;
        this.tx = tx;
        period = env.getProperty("AIOPS_INVESTIGATION_BUDGET_PERIOD", "development");
        long ceiling = switch (period) {
            case "development" -> 120_000_000L;
            case "monthly" -> 20_000_000L;
            default -> throw new IllegalArgumentException("Unknown investigation budget period");
        };
        // Default development allocation is the schedule's 35 USD for tuning and debugging.
        limit = env.getProperty("AIOPS_INVESTIGATION_ACCOUNT_LIMIT_MICROS", Long.class,
                Math.min(35_000_000L, ceiling));
        if (limit < 0 || limit > ceiling) throw new IllegalArgumentException("Investigation account limit out of range");
    }

    String account(boolean replay) {
        String name = period.equals("monthly") ? "monthly-" + YearMonth.now(ZoneOffset.UTC) : period;
        return replay ? "replay-" + name : name;
    }

    long limitMicros() { return limit; }

    boolean exhausted(boolean replay) {
        var committed = jdbc.queryForObject("""
                SELECT COALESCE(MAX(committed_micros),0) FROM model_budget_account WHERE account_key=?
                """, Long.class, account(replay));
        return committed == null || committed >= limit;
    }

    boolean reserve(String account, String attempt, int call, long amount) {
        return reserve(account, attempt, call, amount, "MODEL");
    }
    boolean reserveSearch(String account, String attempt, int call, long amount) {
        return reserve(account, attempt, call, amount, "SEARCH");
    }
    private boolean reserve(String account, String attempt, int call, long amount, String kind) {
        if (amount <= 0 || amount > limit) return false;
        return Boolean.TRUE.equals(tx.execute(status -> {
            jdbc.update("INSERT INTO model_budget_account(account_key) VALUES (?) ON DUPLICATE KEY UPDATE account_key=account_key", account);
            int changed = jdbc.update("""
                    UPDATE model_budget_account SET committed_micros=committed_micros+?
                    WHERE account_key=? AND committed_micros<=?
                    """, amount, account, limit - amount);
            if (changed == 0) return false;
            jdbc.update("""
                    INSERT INTO model_call_charge(attempt_id,call_number,account_key,reserved_micros,charge_kind)
                    VALUES (?,?,?,?,?)
                    """, attempt, call, account, amount, kind);
            return true;
        }));
    }

    void settle(String account, String attempt, int call, long reserved, long usage) {
        settle(account, attempt, call, reserved, usage, "MODEL");
    }
    void settleSearch(String account, String attempt, int call, long unitPrice) {
        settle(account, attempt, call, unitPrice, unitPrice, "SEARCH");
    }
    private void settle(String account, String attempt, int call, long reserved, long usage, String kind) {
        tx.executeWithoutResult(status -> {
            int changed = jdbc.update("""
                    UPDATE model_call_charge SET usage_micros=?
                    WHERE attempt_id=? AND charge_kind=? AND call_number=? AND account_key=? AND usage_micros IS NULL
                    """, usage, attempt, kind, call, account);
            if (changed == 1)
                jdbc.update("UPDATE model_budget_account SET committed_micros=committed_micros-?+? WHERE account_key=?",
                        reserved, usage, account);
        });
    }
}
