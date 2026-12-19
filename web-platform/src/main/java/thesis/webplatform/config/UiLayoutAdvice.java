package thesis.webplatform.config;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.ControllerAdvice;
import org.springframework.web.bind.annotation.ModelAttribute;
import thesis.webplatform.account.AccountPrincipal;

/** Presentation only; AccountSessionFilter still validates current authorization. */
@ControllerAdvice
public class UiLayoutAdvice {
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    private org.springframework.jdbc.core.JdbcTemplate jdbc;
    @Value("${thesis.chat.enabled:false}") private boolean chatEnabled;
    private final boolean mediaEnabled;
    public UiLayoutAdvice(@Value("${thesis.media.enabled:false}") boolean mediaEnabled) {
        this.mediaEnabled = mediaEnabled;
    }
    public record Layout(boolean authenticated, boolean admin, boolean restricted,
                         boolean mediaEnabled, String path) {}
    @ModelAttribute("uiAdminOwner")
    public String adminOwner(Authentication authentication,HttpServletRequest request) {
        String value="";
        if(authentication!=null&&authentication.getPrincipal() instanceof AccountPrincipal p
                &&p.role()==thesis.webplatform.account.Account.Role.ADMIN&&!p.mustChangePassword()) {
            value=p.id()+":"+p.securityRevision();
        }
        request.setAttribute("uiAdminOwner",value);
        return value;
    }
    @ModelAttribute("uiChatAvailable")
    public boolean chatAvailable(HttpServletRequest request) {
        String path=request.getRequestURI();
        if(!(path.equals("/")||path.equals("/chat")||path.equals("/products")||path.startsWith("/products/")||path.equals("/account/conversations")||path.equals("/cart")||path.equals("/checkout")))return false;
        if(!chatEnabled||jdbc==null)return false;
        try { return "AVAILABLE".equals(jdbc.queryForObject("SELECT state FROM publication_control WHERE id=1",String.class)); }
        catch(org.springframework.dao.DataAccessException e) { return false; }
    }
    @ModelAttribute("ui")
    public Layout layout(Authentication authentication, HttpServletRequest request) {
        boolean authenticated = authentication != null && authentication.isAuthenticated()
                && !(authentication instanceof AnonymousAuthenticationToken);
        boolean admin = authenticated && authentication.getAuthorities().stream()
                .anyMatch(authority -> authority.getAuthority().equals("ROLE_ADMIN"));
        boolean restricted = authenticated && authentication.getPrincipal() instanceof AccountPrincipal principal
                && principal.mustChangePassword();
        var layout = new Layout(authenticated, admin, restricted, mediaEnabled, request.getRequestURI());
        // Exception resolvers use a fresh model (for example a malformed catalog filter).
        // Keep the same safe presentation state available to their error templates.
        request.setAttribute("ui", layout);
        return layout;
    }
}
