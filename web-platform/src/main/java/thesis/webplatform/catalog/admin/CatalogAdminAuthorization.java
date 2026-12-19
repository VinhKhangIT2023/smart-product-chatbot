package thesis.webplatform.catalog.admin;

import org.springframework.jdbc.core.JdbcTemplate;
import thesis.webplatform.account.AccountPrincipal;
import thesis.webplatform.catalog.CatalogRequestException;

/** Called only inside a catalog mutation transaction after the publication lock. */
final class CatalogAdminAuthorization {
    private record Actor(String role,boolean locked,boolean verified,boolean forced,long revision) {}
    private CatalogAdminAuthorization() {}
    static void require(JdbcTemplate jdbc,AccountPrincipal principal){
        if(principal==null)throw error(401,"AUTHENTICATION_REQUIRED","Vui lòng đăng nhập.");
        var rows=jdbc.query("SELECT role,locked,(email_verified_at IS NOT NULL),must_change_password,security_revision FROM accounts WHERE id=? FOR UPDATE",(r,n)->new Actor(r.getString(1),r.getBoolean(2),r.getBoolean(3),r.getBoolean(4),r.getLong(5)),principal.id());
        if(rows.isEmpty())throw error(401,"SESSION_EXPIRED","Phiên đăng nhập đã hết hiệu lực.");var a=rows.get(0);
        if(a.revision()!=principal.securityRevision()||!a.role().equals(principal.role().name())||a.locked()||!a.verified()||a.forced()!=principal.mustChangePassword())throw error(401,"SESSION_EXPIRED","Phiên đăng nhập đã hết hiệu lực.");
        if(!a.role().equals("ADMIN")||a.forced())throw error(403,"ACCESS_DENIED","Bạn không có quyền thực hiện thao tác này.");
    }
    static CatalogRequestException error(int status,String code,String message){return new CatalogRequestException(status,code,message);}
    static void uuid(String value){try{if(value==null||!java.util.UUID.fromString(value).toString().equals(value))throw new IllegalArgumentException();}catch(IllegalArgumentException e){throw CatalogAdminReadService.invalid();}}
}
