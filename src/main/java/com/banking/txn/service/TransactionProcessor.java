package com.banking.txn.service;

import com.banking.txn.exception.BankingException;
import com.banking.txn.model.TransactionRequest;
import com.banking.txn.model.TransactionResult;
import com.banking.txn.model.TransactionStatus;
import com.banking.txn.model.TransactionType;

import javax.sql.DataSource;
import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

public class TransactionProcessor {
    private final DataSource dataSource;

    public TransactionProcessor(DataSource dataSource) {
        this.dataSource = dataSource;
    }

    private record LockedAccount(long id, String number, String status, BigDecimal balance) {
    }

    public TransactionResult process(TransactionRequest req) {
        try {
            validate(req);
            try (Connection conn = dataSource.getConnection()) {
                conn.setAutoCommit(false);
                try {
                    if (exists(conn, req.transactionId())) {
                        throw new BankingException("Duplicate transactionId", TransactionStatus.REJECTED, "DUPLICATE_TRANSACTION");
                    }

                    List<LockedAccount> locked = lockAccounts(conn, req);
                    checkActive(locked);

                    BigDecimal srcBefore = null, srcAfter = null, dstBefore = null, dstAfter = null;

                    if (req.type() == TransactionType.DEPOSIT) {
                        LockedAccount dst = locked.get(0);
                        dstBefore = dst.balance();
                        dstAfter = dstBefore.add(req.amount());
                        updateBalance(conn, dst.id(), dstAfter);
                    } else if (req.type() == TransactionType.WITHDRAWAL) {
                        LockedAccount src = locked.get(0);
                        srcBefore = src.balance();
                        if (srcBefore.compareTo(req.amount()) < 0) {
                            throw new BankingException("Insufficient balance", TransactionStatus.REJECTED, "INSUFFICIENT_BALANCE");
                        }
                        srcAfter = srcBefore.subtract(req.amount());
                        updateBalance(conn, src.id(), srcAfter);
                    } else {
                        LockedAccount src = byNumber(locked, req.sourceAccount());
                        LockedAccount dst = byNumber(locked, req.destinationAccount());
                        srcBefore = src.balance();
                        dstBefore = dst.balance();
                        if (srcBefore.compareTo(req.amount()) < 0) {
                            throw new BankingException("Insufficient balance", TransactionStatus.REJECTED, "INSUFFICIENT_BALANCE");
                        }
                        srcAfter = srcBefore.subtract(req.amount());
                        dstAfter = dstBefore.add(req.amount());
                        updateBalance(conn, src.id(), srcAfter);
                        updateBalance(conn, dst.id(), dstAfter);
                    }

                    Long srcId = idOrNull(locked, req.sourceAccount());
                    Long dstId = idOrNull(locked, req.destinationAccount());
                    long txnPkId = insertTxn(conn, req, srcId, dstId, TransactionStatus.SUCCESS, null);
                    insertAudit(conn, req.transactionId(), txnPkId, srcId != null ? srcId : dstId,
                            "COMMITTED", "SUCCESS", srcBefore != null ? srcBefore : dstBefore,
                            srcAfter != null ? srcAfter : dstAfter, null, "Committed");
                    conn.commit();

                    return new TransactionResult(req.transactionId(), TransactionStatus.SUCCESS, "NONE",
                            "Completed", srcAfter, dstAfter);
                } catch (SQLException e) {
                    rollback(conn);
                    String cat = "23505".equals(e.getSQLState()) ? "DUPLICATE_TRANSACTION"
                            : "23514".equals(e.getSQLState()) ? "INSUFFICIENT_BALANCE" : "DB_ERROR";
                    TransactionStatus st = "DB_ERROR".equals(cat) ? TransactionStatus.FAILED : TransactionStatus.REJECTED;
                    recordFailure(req, st, cat, e.getMessage());
                    return new TransactionResult(req.transactionId(), st, cat, e.getMessage(), null, null);
                } catch (BankingException e) {
                    rollback(conn);
                    recordFailure(req, e.getStatus(), e.getErrorCategory(), e.getMessage());
                    return new TransactionResult(req.transactionId(), e.getStatus(), e.getErrorCategory(), e.getMessage(), null, null);
                }
            }
        } catch (BankingException e) {
            recordFailure(req, e.getStatus(), e.getErrorCategory(), e.getMessage());
            return new TransactionResult(req == null ? null : req.transactionId(), e.getStatus(), e.getErrorCategory(), e.getMessage(), null, null);
        } catch (SQLException e) {
            return new TransactionResult(req == null ? null : req.transactionId(), TransactionStatus.FAILED, "CONNECTION_ERROR", e.getMessage(), null, null);
        }
    }

    private void validate(TransactionRequest req) {
        if (req == null || req.transactionId() == null || req.transactionId().isBlank() || req.type() == null) {
            throw new BankingException("Invalid request", TransactionStatus.REJECTED, "INVALID_TRANSACTION");
        }
        if (req.amount() == null || req.amount().compareTo(BigDecimal.ZERO) <= 0) {
            throw new BankingException("Amount must be positive", TransactionStatus.REJECTED, "INVALID_TRANSACTION");
        }
        switch (req.type()) {
            case DEPOSIT -> {
                if (req.destinationAccount() == null || req.destinationAccount().isBlank()) {
                    throw new BankingException("Missing destinationAccount", TransactionStatus.REJECTED, "INVALID_TRANSACTION");
                }
            }
            case WITHDRAWAL -> {
                if (req.sourceAccount() == null || req.sourceAccount().isBlank()) {
                    throw new BankingException("Missing sourceAccount", TransactionStatus.REJECTED, "INVALID_TRANSACTION");
                }
            }
            case TRANSFER -> {
                if (req.sourceAccount() == null || req.sourceAccount().isBlank()
                        || req.destinationAccount() == null || req.destinationAccount().isBlank()
                        || req.sourceAccount().equals(req.destinationAccount())) {
                    throw new BankingException("Invalid transfer accounts", TransactionStatus.REJECTED, "INVALID_TRANSACTION");
                }
            }
        }
    }

    private boolean exists(Connection conn, String txnId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("SELECT 1 FROM transaction WHERE transaction_id = ?")) {
            ps.setString(1, txnId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        }
    }

    private List<LockedAccount> lockAccounts(Connection conn, TransactionRequest req) throws SQLException {
        List<String> nums = new ArrayList<>();
        if (req.sourceAccount() != null && !req.sourceAccount().isBlank()) nums.add(req.sourceAccount().trim());
        if (req.destinationAccount() != null && !req.destinationAccount().isBlank()) nums.add(req.destinationAccount().trim());

        List<LockedAccount> found = new ArrayList<>();
        for (String n : nums) {
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT account_id, account_number, status, balance FROM account WHERE account_number = ?")) {
                ps.setString(1, n);
                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next()) {
                        throw new BankingException("Account not found", TransactionStatus.REJECTED, "ACCOUNT_NOT_FOUND");
                    }
                    found.add(new LockedAccount(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getBigDecimal(4)));
                }
            }
        }

        found.sort(Comparator.comparingLong(LockedAccount::id));
        List<LockedAccount> locked = new ArrayList<>(found.size());
        for (LockedAccount a : found) {
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT account_id, account_number, status, balance FROM account WHERE account_id = ? FOR UPDATE")) {
                ps.setLong(1, a.id());
                try (ResultSet rs = ps.executeQuery()) {
                    rs.next();
                    locked.add(new LockedAccount(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getBigDecimal(4)));
                }
            }
        }
        return locked;
    }

    private void checkActive(List<LockedAccount> locked) {
        for (LockedAccount a : locked) {
            if (!"ACTIVE".equals(a.status())) {
                throw new BankingException("Account inactive", TransactionStatus.REJECTED, "INVALID_TRANSACTION");
            }
        }
    }

    private LockedAccount byNumber(List<LockedAccount> list, String num) {
        return list.stream().filter(a -> a.number().equals(num)).findFirst().orElseThrow();
    }

    private Long idOrNull(List<LockedAccount> list, String num) {
        return (num == null || num.isBlank()) ? null : byNumber(list, num.trim()).id();
    }

    private void updateBalance(Connection conn, long id, BigDecimal balance) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "UPDATE account SET balance = ?, version = version + 1, updated_at = CURRENT_TIMESTAMP WHERE account_id = ?")) {
            ps.setBigDecimal(1, balance);
            ps.setLong(2, id);
            ps.executeUpdate();
        }
    }

    private long insertTxn(Connection conn, TransactionRequest req, Long srcId, Long dstId,
                           TransactionStatus status, String reason) throws SQLException {
        String sql = """
                INSERT INTO transaction (transaction_id, txn_type, source_account_id, destination_account_id,
                    amount, status, failure_reason, channel, completed_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, CURRENT_TIMESTAMP) RETURNING txn_pk_id
                """;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, req.transactionId());
            ps.setString(2, req.type().name());
            if (srcId != null) ps.setLong(3, srcId); else ps.setNull(3, Types.BIGINT);
            if (dstId != null) ps.setLong(4, dstId); else ps.setNull(4, Types.BIGINT);
            ps.setBigDecimal(5, req.amount());
            ps.setString(6, status.name());
            if (reason != null) ps.setString(7, reason); else ps.setNull(7, Types.VARCHAR);
            ps.setString(8, req.channel());
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getLong(1);
            }
        }
    }

    private void insertAudit(Connection conn, String txnId, Long txnPkId, Long acctId, String step,
                             String outcome, BigDecimal before, BigDecimal after, String cat, String msg) throws SQLException {
        String sql = """
                INSERT INTO transaction_audit (transaction_id, txn_pk_id, account_id, step_name,
                    outcome_status, balance_before, balance_after, thread_name, error_category, detail_message)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, txnId);
            if (txnPkId != null) ps.setLong(2, txnPkId); else ps.setNull(2, Types.BIGINT);
            if (acctId != null) ps.setLong(3, acctId); else ps.setNull(3, Types.BIGINT);
            ps.setString(4, step);
            ps.setString(5, outcome);
            if (before != null) ps.setBigDecimal(6, before); else ps.setNull(6, Types.NUMERIC);
            if (after != null) ps.setBigDecimal(7, after); else ps.setNull(7, Types.NUMERIC);
            ps.setString(8, Thread.currentThread().getName());
            if (cat != null) ps.setString(9, cat); else ps.setNull(9, Types.VARCHAR);
            ps.setString(10, msg);
            ps.executeUpdate();
        }
    }

    private void recordFailure(TransactionRequest req, TransactionStatus status, String cat, String reason) {
        if (req == null || req.transactionId() == null || req.transactionId().isBlank() || req.type() == null) return;
        String safeReason = (reason == null || reason.isBlank()) ? cat : reason;
        try (Connection conn = dataSource.getConnection()) {
            conn.setAutoCommit(false);
            Long srcId = findId(conn, req.sourceAccount());
            Long dstId = findId(conn, req.destinationAccount());
            String sql = """
                    INSERT INTO failed_transaction (transaction_id, source_account_id, dest_account_id,
                        txn_type, attempted_amount, outcome_status, error_category, failure_reason, thread_name)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                    """;
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, req.transactionId());
                if (srcId != null) ps.setLong(2, srcId); else ps.setNull(2, Types.BIGINT);
                if (dstId != null) ps.setLong(3, dstId); else ps.setNull(3, Types.BIGINT);
                ps.setString(4, req.type().name());
                if (req.amount() != null) ps.setBigDecimal(5, req.amount()); else ps.setNull(5, Types.NUMERIC);
                ps.setString(6, status.name());
                ps.setString(7, cat);
                ps.setString(8, safeReason);
                ps.setString(9, Thread.currentThread().getName());
                ps.executeUpdate();
            }
            insertAudit(conn, req.transactionId(), null, srcId != null ? srcId : dstId,
                    status.name(), status.name(), null, null, cat, safeReason);
            conn.commit();
        } catch (SQLException ignored) {
        }
    }

    private Long findId(Connection conn, String num) {
        if (num == null || num.isBlank()) return null;
        try (PreparedStatement ps = conn.prepareStatement("SELECT account_id FROM account WHERE account_number = ?")) {
            ps.setString(1, num.trim());
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getLong(1) : null;
            }
        } catch (SQLException e) {
            return null;
        }
    }

    private void rollback(Connection conn) {
        try {
            conn.rollback();
        } catch (SQLException ignored) {
        }
    }
}