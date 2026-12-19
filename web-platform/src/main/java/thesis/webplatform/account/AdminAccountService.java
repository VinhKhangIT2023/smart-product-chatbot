package thesis.webplatform.account;

import jakarta.validation.Validator;
import java.time.*;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import thesis.webplatform.mail.*;

@Service
public class AdminAccountService {
    public record UserView(String id,String email,String display_name,String role,boolean locked,boolean verified,boolean must_change_password,long security_revision) {}
    public record Page(List<UserView> items,long total,int page,int size) {}
    public record Filter(String keyword,String role,Boolean locked,Boolean verified,int page,int size) {
        public Filter{
            keyword=keyword==null?"":keyword.trim();
            if(keyword.length()>200||page<0||size<1||size>100||role!=null&&!Set.of("MEMBER","ADMIN").contains(role))throw invalid();
        }
    }
    private final AccountRepository accounts;
    private final JdbcTemplate jdbc;
    private final PasswordEncoder passwords;
    private final Validator validator;
    private final EmailService email;
    private final Clock clock;
    public AdminAccountService(AccountRepository accounts,JdbcTemplate jdbc,PasswordEncoder passwords,Validator validator,EmailService email,Clock clock){
        this.accounts=accounts;this.jdbc=jdbc;this.passwords=passwords;this.validator=validator;this.email=email;this.clock=clock;
    }
    public static AdminAccountException invalid(){return new AdminAccountException(422,"INVALID_ACCOUNT_INPUT","Thông tin tài khoản hoặc bộ lọc không hợp lệ.");}
    private LocalDateTime now(){return LocalDateTime.ofInstant(clock.instant(),ZoneOffset.UTC);}
    private Account actor(AccountPrincipal principal,boolean lock){
        if(principal==null)throw new AdminAccountException(401,"AUTHENTICATION_REQUIRED","Vui lòng đăng nhập.");
        var account=(lock?accounts.findForUpdate(principal.id()):accounts.findById(principal.id())).orElseThrow(()->new AdminAccountException(401,"SESSION_EXPIRED","Phiên đăng nhập đã hết hiệu lực."));
        if(!principal.isCurrent(account))throw new AdminAccountException(401,"SESSION_EXPIRED","Phiên đăng nhập đã hết hiệu lực.");
        if(account.getRole()!=Account.Role.ADMIN||account.isMustChangePassword())throw new AdminAccountException(403,"ACCESS_DENIED","Bạn không có quyền thực hiện thao tác này.");
        return account;
    }
    private void guard(){jdbc.queryForObject("SELECT revision FROM admin_guard WHERE id=1 FOR UPDATE",Long.class);}
    private UserView view(Account a){return new UserView(a.getPublicId(),a.getEmailDelivery(),a.getDisplayName(),a.getRole().name(),a.isLocked(),a.getEmailVerifiedAt()!=null,a.isMustChangePassword(),a.getSecurityRevision());}
    @Transactional(readOnly=true)
    public Page list(AccountPrincipal principal,Filter filter){
        actor(principal,false);
        String where=" WHERE (email_login LIKE ? ESCAPE '!' OR display_name LIKE ? ESCAPE '!')";
        var values=new ArrayList<Object>();String keyword="%"+filter.keyword().replace("!","!!").replace("%","!%").replace("_","!_")+"%";values.add(keyword);values.add(keyword);
        if(filter.role()!=null){where+=" AND role=?";values.add(filter.role());}
        if(filter.locked()!=null){where+=" AND locked=?";values.add(filter.locked());}
        if(filter.verified()!=null){where+=" AND (email_verified_at IS NOT NULL)=?";values.add(filter.verified());}
        long count=jdbc.queryForObject("SELECT COUNT(*) FROM accounts"+where,Long.class,values.toArray());values.add(filter.size());values.add((long)filter.page()*filter.size());
        var users=jdbc.query("SELECT public_id,email_delivery,display_name,role,locked,(email_verified_at IS NOT NULL),must_change_password,security_revision FROM accounts"+where+" ORDER BY id LIMIT ? OFFSET ?",
                (r,n)->new UserView(r.getString(1),r.getString(2),r.getString(3),r.getString(4),r.getBoolean(5),r.getBoolean(6),r.getBoolean(7),r.getLong(8)),values.toArray());
        return new Page(users,count,filter.page(),filter.size());
    }
    @Transactional
    public UserView create(AccountPrincipal principal,String address,String name,String temporaryPassword,String role){
        return create(principal,address,name,temporaryPassword,role,UUID.randomUUID().toString());
    }
    @Transactional
    public UserView create(AccountPrincipal principal,String address,String name,String temporaryPassword,String role,String requestId){
        if(role==null||!Set.of("MEMBER","ADMIN").contains(role))throw invalid();
        var input=AccountInputs.registration(validator,address,name,temporaryPassword,temporaryPassword);
        guard();var actor=actor(principal,true);
        if(!jdbc.queryForList("SELECT id FROM accounts WHERE email_login=? FOR UPDATE",input.login()).isEmpty())throw new AdminAccountException(409,"EMAIL_ALREADY_EXISTS","Email này đã được đăng ký.");
        var target=accounts.saveAndFlush(Account.adminCreated(input.login(),input.delivery(),input.displayName(),passwords.encode(temporaryPassword),Account.Role.valueOf(role),now()));
        email.enqueue(target,TokenPurpose.VERIFY_EMAIL);
        audit(actor,target,"CREATE",null,null,requestId);jdbc.update("UPDATE admin_guard SET revision=revision+1 WHERE id=1");return view(target);
    }
    @Transactional
    public UserView change(AccountPrincipal principal,String targetPublicId,long expectedRevision,String action,String role){
        return change(principal,targetPublicId,expectedRevision,action,role,UUID.randomUUID().toString());
    }
    @Transactional
    public UserView change(AccountPrincipal principal,String targetPublicId,long expectedRevision,String action,String role,String requestId){
        if(expectedRevision<0||!Set.of("ROLE","LOCK","UNLOCK").contains(action))throw invalid();
        if(action.equals("ROLE")&&(role==null||!Set.of("MEMBER","ADMIN").contains(role)))throw invalid();
        guard();
        // Serialize all demotions/locks before current reads: unverified ADMINs cannot replace the last usable one.
        var usable=jdbc.queryForList("SELECT id FROM accounts WHERE role='ADMIN' AND locked=FALSE AND email_verified_at IS NOT NULL ORDER BY id FOR UPDATE",Long.class);
        var actor=actor(principal,true);
        var ids=jdbc.queryForList("SELECT id FROM accounts WHERE public_id=? FOR UPDATE",Long.class,targetPublicId);
        if(ids.isEmpty())throw new AdminAccountException(404,"ACCOUNT_NOT_FOUND","Không tìm thấy tài khoản.");
        var target=accounts.findForUpdate(ids.get(0)).orElseThrow();
        if(target.getSecurityRevision()!=expectedRevision)throw new AdminAccountException(409,"ACCOUNT_REVISION_CONFLICT","Tài khoản đã thay đổi. Vui lòng tải lại danh sách.");
        var newRole=action.equals("ROLE")?Account.Role.valueOf(role):target.getRole();boolean newLocked=action.equals("LOCK")||!action.equals("UNLOCK")&&target.isLocked();
        if(target.getRole()==newRole&&target.isLocked()==newLocked)return view(target);
        if(usable.contains(target.getId())&&(newRole!=Account.Role.ADMIN||newLocked)&&usable.size()==1)throw new AdminAccountException(409,"LAST_USABLE_ADMIN","Không thể khóa hoặc hạ quyền quản trị viên cuối có thể đăng nhập.");
        var beforeRole=target.getRole().name();boolean beforeLocked=target.isLocked();
        target.changeAccess(newRole,newLocked,now());accounts.flush();email.revokeForAccount(target.getId());
        audit(actor,target,action,beforeRole,beforeLocked,requestId);jdbc.update("UPDATE admin_guard SET revision=revision+1 WHERE id=1");return view(target);
    }
    private void audit(Account actor,Account target,String action,String beforeRole,Boolean beforeLocked,String requestId){
        if(requestId==null||!UUID.fromString(requestId).toString().equals(requestId))throw new IllegalArgumentException("Server request ID is invalid.");
        jdbc.update("INSERT INTO admin_audit(actor_id,target_account_id,action,before_role,after_role,before_locked,after_locked,occurred_at,request_id) VALUES(?,?,?,?,?,?,?,?,?)",actor.getId(),target.getId(),action,beforeRole,target.getRole().name(),beforeLocked,target.isLocked(),now(),requestId);
    }
}
