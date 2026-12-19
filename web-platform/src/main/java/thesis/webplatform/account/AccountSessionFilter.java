package thesis.webplatform.account;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;
import thesis.webplatform.config.ApiResponses;

/** Database state, rather than cached session authorities, decides whether an account is still usable. */
public final class AccountSessionFilter extends OncePerRequestFilter {
    private final AccountRepository accounts;
    public AccountSessionFilter(AccountRepository accounts) { this.accounts=accounts; }

    @Override protected boolean shouldNotFilter(HttpServletRequest request) {
        // The signed browser return only locates a destination. That destination checks the session.
        return "GET".equals(request.getMethod())
            && request.getRequestURI().equals(request.getContextPath()+"/payments/vnpay/return");
    }

    @Override protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                              FilterChain chain) throws ServletException, IOException {
        var authentication=SecurityContextHolder.getContext().getAuthentication();
        if (authentication!=null && authentication.getPrincipal() instanceof AccountPrincipal principal) {
            var account=accounts.findById(principal.id());
            if (account.isEmpty() || !principal.isCurrent(account.get())) {
                var session=request.getSession(false);
                if (session!=null) session.invalidate();
                SecurityContextHolder.clearContext();
                if (ApiResponses.isApi(request)) ApiResponses.writeError(response,401,"SESSION_EXPIRED","Phiên đăng nhập đã hết hiệu lực. Vui lòng đăng nhập lại.");
                else AccountNavigation.authenticationRequired(request,response);
                return;
            }
            String path=request.getServletPath();
            if (principal.mustChangePassword() && !allowedWhileChangingPassword(request.getMethod(),path)) {
                if (ApiResponses.isApi(request)) ApiResponses.writeError(response,403,"PASSWORD_CHANGE_REQUIRED","Vui lòng đổi mật khẩu trước khi tiếp tục.");
                else response.sendError(HttpServletResponse.SC_FORBIDDEN);
                return;
            }
        }
        chain.doFilter(request,response);
    }

    private boolean allowedWhileChangingPassword(String method,String path) {
        return "GET".equals(method) && ("/account/password".equals(path) || "/css/app.css".equals(path) || "/js/account.js".equals(path))
                || "POST".equals(method) && ("/auth/password/change".equals(path) || "/auth/logout".equals(path));
    }
}
