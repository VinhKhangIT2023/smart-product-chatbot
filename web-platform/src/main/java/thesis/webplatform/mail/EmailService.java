package thesis.webplatform.mail;

import jakarta.validation.Validator;
import java.time.*;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import thesis.webplatform.account.*;

@Service
public class EmailService {
    private final JdbcTemplate jdbc;
    private final AccountRepository accounts;
    private final TokenCodec tokens;
    private final PasswordEncoder passwords;
    private final Validator validator;
    private final Clock clock;
    public EmailService(JdbcTemplate jdbc,AccountRepository accounts,TokenCodec tokens,
                        PasswordEncoder passwords,Validator validator,Clock clock) {
        this.jdbc=jdbc; this.accounts=accounts; this.tokens=tokens; this.passwords=passwords;
        this.validator=validator; this.clock=clock;
    }
    private LocalDateTime now() { return LocalDateTime.ofInstant(clock.instant(),ZoneOffset.UTC); }

    /** Caller already holds the account lock (or has inserted a new account) in the same transaction. */
    @Transactional
    public void enqueue(Account account,TokenPurpose purpose) {
        LocalDateTime now=now();
        // Use current locking reads: an earlier ID lookup may have established an old REPEATABLE_READ snapshot.
        var active=jdbc.queryForList("SELECT id FROM mail_tasks WHERE account_id=? AND purpose=? AND state IN ('QUEUED','SENDING','RETRY') FOR UPDATE",account.getId(),purpose.name());
        if (!active.isEmpty()) return;
        var recent=jdbc.query("SELECT requested_at FROM mail_tasks WHERE account_id=? AND purpose=? AND requested_at>? FOR UPDATE",
                (r,n)->r.getObject(1,LocalDateTime.class),account.getId(),purpose.name(),now.minusHours(1));
        if (recent.size()>=5 || recent.stream().anyMatch(time->time.isAfter(now.minusSeconds(60)))) return;
        jdbc.update("INSERT INTO mail_tasks(public_id,account_id,purpose,state,requested_security_revision,requested_at,next_attempt_at) VALUES(?,?,?,'QUEUED',?,?,?)",
                UUID.randomUUID().toString(),account.getId(),purpose.name(),account.getSecurityRevision(),now,now);
    }

    @Transactional
    public void request(String email,TokenPurpose purpose) {
        String key=AccountInputs.emailKey(validator,email);
        var found=jdbc.query("SELECT id FROM accounts WHERE email_login=?",(r,n)->r.getLong(1),key);
        if (found.isEmpty()) return;
        var account=accounts.findForUpdate(found.get(0)).orElseThrow();
        if (eligible(account,purpose)) enqueue(account,purpose);
    }
    private boolean eligible(Account account,TokenPurpose purpose) {
        // Password reset may change a locked account's password, but never unlock or verify it.
        return purpose==TokenPurpose.VERIFY_EMAIL ? account.getEmailVerifiedAt()==null : account.getEmailVerifiedAt()!=null;
    }

    /** All mutating paths lock account -> task/token; SMTP never holds these locks. */
    @Transactional
    public Optional<ClaimedMail> claimNext() {
        LocalDateTime now=now();
        var candidates=jdbc.query("SELECT id,account_id FROM mail_tasks WHERE ((state IN ('QUEUED','RETRY') AND next_attempt_at<=?) OR (state='SENDING' AND lease_until<=?)) ORDER BY requested_at,id LIMIT 1",
                (r,n)->new Candidate(r.getLong(1),r.getLong(2)),now,now);
        if (candidates.isEmpty()) return Optional.empty();
        var candidate=candidates.get(0);
        var account=accounts.findForUpdate(candidate.accountId()).orElseThrow();
        var task=task(candidate.id(),true);
        if (!due(task,now)) return Optional.empty();
        if (task.revision()!=account.getSecurityRevision() || !eligible(account,task.purpose()) || task.attempts()>=3) {
            revokePurpose(account.getId(),task.purpose(),now);
            fail(task.id(),now,task.attempts()>=3 ? "RETRY_EXHAUSTED" : "ACCOUNT_CHANGED");
            return Optional.empty();
        }
        var minted=tokens.mint();
        try {
            String claim=UUID.randomUUID().toString();
            revokePurpose(account.getId(),task.purpose(),now);
            jdbc.update("INSERT INTO account_tokens(account_id,purpose,token_hash,issued_security_revision,issued_claim_id,issued_at,expires_at) VALUES(?,?,?,?,?,?,?)",
                    account.getId(),task.purpose().name(),minted.hashForPersistence(),account.getSecurityRevision(),claim,now,now.plus(task.purpose().lifetime()));
            jdbc.update("UPDATE mail_tasks SET state='SENDING',attempt_count=attempt_count+1,lease_owner=?,lease_until=?,next_attempt_at=NULL,error_code=NULL WHERE id=?",
                    claim,now.plusSeconds(60),task.id());
            return Optional.of(new ClaimedMail(task.id(),account.getId(),claim,task.purpose(),account.getEmailDelivery(),minted));
        } catch (RuntimeException e) { minted.release(); throw e; }
    }
    private boolean due(Task task,LocalDateTime now) {
        return (task.state().equals("SENDING") && task.leaseUntil()!=null && !task.leaseUntil().isAfter(now))
                || ((task.state().equals("QUEUED") || task.state().equals("RETRY")) && task.nextAttempt()!=null && !task.nextAttempt().isAfter(now));
    }

    @Transactional
    public void finish(ClaimedMail mail,MailTransport.Result result) {
        LocalDateTime now=now();
        var account=accounts.findForUpdate(mail.accountId()).orElseThrow();
        var task=task(mail.taskId(),true);
        // Late completions cannot modify a successor's lease or token.
        if (!task.state().equals("SENDING") || !mail.claimId().equals(task.claim()) || !task.leaseUntil().isAfter(now)) return;
        if (task.revision()!=account.getSecurityRevision() || !eligible(account,task.purpose())) {
            revokePurpose(account.getId(),task.purpose(),now); fail(task.id(),now,"ACCOUNT_CHANGED"); return;
        }
        if (result==MailTransport.Result.SMTP_ACKNOWLEDGED) {
            jdbc.update("UPDATE mail_tasks SET state='SENT',sent_at=?,completed_at=?,lease_owner=NULL,lease_until=NULL,error_code=NULL WHERE id=?",now,now,task.id());
        } else {
            jdbc.update("UPDATE account_tokens SET revoked_at=? WHERE issued_claim_id=? AND consumed_at IS NULL AND revoked_at IS NULL",now,mail.claimId());
            String error=result==MailTransport.Result.RECIPIENT_NOT_ALLOWED ? "RECIPIENT_NOT_ALLOWED" : "SMTP_FAILED_OR_UNKNOWN";
            if (task.attempts()>=3 || result==MailTransport.Result.RECIPIENT_NOT_ALLOWED) fail(task.id(),now,error);
            else jdbc.update("UPDATE mail_tasks SET state='RETRY',next_attempt_at=?,lease_owner=NULL,lease_until=NULL,error_code=? WHERE id=?",
                    now.plusSeconds(task.attempts()==1 ? 30 : 120),error,task.id());
        }
    }
    private void fail(long id,LocalDateTime now,String code) {
        jdbc.update("UPDATE mail_tasks SET state='FAILED',completed_at=?,lease_owner=NULL,lease_until=NULL,next_attempt_at=NULL,error_code=? WHERE id=?",now,code,id);
    }

    @Transactional(readOnly=true)
    public boolean isValid(String raw,TokenPurpose purpose) {
        var hash=tokens.hashForLookup(raw);
        if (hash.isEmpty()) return false;
        return Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS(SELECT 1 FROM account_tokens t JOIN accounts a ON a.id=t.account_id WHERE t.token_hash=? AND t.purpose=? AND t.issued_security_revision=a.security_revision AND t.expires_at>? AND t.consumed_at IS NULL AND t.revoked_at IS NULL AND "+
                (purpose==TokenPurpose.VERIFY_EMAIL ? "a.email_verified_at IS NULL" : "a.email_verified_at IS NOT NULL")+
                ")",Boolean.class,hash.get(),purpose.name(),now()));
    }

    @Transactional
    public void verify(String raw) {
        consume(raw,TokenPurpose.VERIFY_EMAIL,null,null);
    }
    @Transactional
    public void reset(String raw,String password,String confirmation) {
        AccountInputs.password(password,confirmation);
        consume(raw,TokenPurpose.RESET_PASSWORD,password,confirmation);
    }
    private void consume(String raw,TokenPurpose purpose,String password,String confirmation) {
        String hash=tokens.hashForLookup(raw).orElseThrow(InvalidEmailTokenException::new);
        var ids=jdbc.query("SELECT account_id FROM account_tokens WHERE token_hash=?",(r,n)->r.getLong(1),hash);
        if (ids.isEmpty()) throw new InvalidEmailTokenException();
        var account=accounts.findForUpdate(ids.get(0)).orElseThrow(InvalidEmailTokenException::new);
        var matches=jdbc.query("SELECT id,issued_security_revision,expires_at,consumed_at,revoked_at,purpose FROM account_tokens WHERE token_hash=? FOR UPDATE",
                (r,n)->new Token(r.getLong(1),r.getLong(2),r.getObject(3,LocalDateTime.class),r.getObject(4,LocalDateTime.class),r.getObject(5,LocalDateTime.class),r.getString(6)),hash);
        LocalDateTime now=now();
        if (matches.isEmpty()) throw new InvalidEmailTokenException();
        var token=matches.get(0);
        if (!token.purpose().equals(purpose.name()) || token.revision()!=account.getSecurityRevision()
                || !token.expiresAt().isAfter(now) || token.consumedAt()!=null || token.revokedAt()!=null || !eligible(account,purpose)) throw new InvalidEmailTokenException();
        if (purpose==TokenPurpose.VERIFY_EMAIL) account.verifyEmail(now);
        else account.changePassword(passwords.encode(password),now);
        accounts.flush();
        jdbc.update("UPDATE account_tokens SET consumed_at=? WHERE id=?",now,token.id());
        revokeForAccount(account.getId());
    }

    @Transactional
    public void revokeForAccount(long accountId) {
        LocalDateTime now=now();
        jdbc.update("UPDATE account_tokens SET revoked_at=? WHERE account_id=? AND consumed_at IS NULL AND revoked_at IS NULL",now,accountId);
        jdbc.update("UPDATE mail_tasks SET state='FAILED',completed_at=?,lease_owner=NULL,lease_until=NULL,next_attempt_at=NULL,error_code='ACCOUNT_CHANGED' WHERE account_id=? AND state IN ('QUEUED','SENDING','RETRY')",now,accountId);
    }
    private void revokePurpose(long accountId,TokenPurpose purpose,LocalDateTime now) {
        jdbc.update("UPDATE account_tokens SET revoked_at=? WHERE account_id=? AND purpose=? AND consumed_at IS NULL AND revoked_at IS NULL",now,accountId,purpose.name());
    }
    private Task task(long id,boolean lock) {
        return jdbc.queryForObject("SELECT id,purpose,state,requested_security_revision,attempt_count,lease_owner,lease_until,next_attempt_at FROM mail_tasks WHERE id=?"+(lock ? " FOR UPDATE" : ""),
                (r,n)->new Task(r.getLong(1),TokenPurpose.valueOf(r.getString(2)),r.getString(3),r.getLong(4),r.getInt(5),r.getString(6),r.getObject(7,LocalDateTime.class),r.getObject(8,LocalDateTime.class)),id);
    }
    private record Candidate(long id,long accountId) {}
    private record Task(long id,TokenPurpose purpose,String state,long revision,int attempts,String claim,LocalDateTime leaseUntil,LocalDateTime nextAttempt) {}
    private record Token(long id,long revision,LocalDateTime expiresAt,LocalDateTime consumedAt,LocalDateTime revokedAt,String purpose) {}
}
