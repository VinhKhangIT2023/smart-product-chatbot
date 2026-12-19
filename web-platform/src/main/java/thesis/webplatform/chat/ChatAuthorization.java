package thesis.webplatform.chat;

import org.springframework.jdbc.core.JdbcTemplate;

final class ChatAuthorization {
    private record AccountState(String role,boolean locked,boolean verified,boolean forced,long revision) {}
    private ChatAuthorization() {}
    static void require(JdbcTemplate jdbc,ChatOwner owner,boolean locking){
        if(owner==null)throw ChatOwner.missing();if(owner.account()==null)return;
        var actor=owner.account();
        var rows=jdbc.query("SELECT role,locked,(email_verified_at IS NOT NULL),must_change_password,security_revision FROM accounts WHERE id=?"+(locking?" FOR SHARE":""),
                (r,n)->new AccountState(r.getString(1),r.getBoolean(2),r.getBoolean(3),r.getBoolean(4),r.getLong(5)),actor.id());
        if(rows.isEmpty())throw expired();var current=rows.get(0);
        if(!current.role().equals(actor.role().name())||current.revision()!=actor.securityRevision()||current.locked()||!current.verified()||current.forced()!=actor.mustChangePassword())throw expired();
        if(current.forced())throw new ChatRequestException(403,"PASSWORD_CHANGE_REQUIRED","Vui lòng đổi mật khẩu trước khi tư vấn.");
    }
    private static ChatRequestException expired(){return new ChatRequestException(401,"SESSION_EXPIRED","Phiên đăng nhập đã hết hiệu lực.");}
}
