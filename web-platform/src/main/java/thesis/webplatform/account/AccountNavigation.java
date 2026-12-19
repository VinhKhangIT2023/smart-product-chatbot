package thesis.webplatform.account;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Set;

/** Only known internal GET destinations. Never replay a saved POST or accept an arbitrary redirect URL. */
public final class AccountNavigation {
    private static final String KEY=AccountNavigation.class.getName()+".target";
    private AccountNavigation() {}
    public static String safe(String value) {
        if(value==null)return null;
        if(Set.of("/cart","/checkout","/account/password","/account/orders","/account/conversations").contains(value))return value;
        if(value.matches("/account/(conversations|orders)\\?page=[0-9]{1,7}")) {
            int page=Integer.parseInt(value.substring(value.indexOf('=')+1));
            return page<=1000000?value.substring(0,value.indexOf('=')+1)+page:null;
        }
        if(value.matches("/account/orders/[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}(/payment-result)?"))return value;
        return null;
    }
    public static void remember(HttpServletRequest request,String target) {
        String safe=safe(target);var session=request.getSession(safe!=null);
        if(session!=null){if(safe==null)session.removeAttribute(KEY);else session.setAttribute(KEY,safe);}
    }
    public static void rememberGet(HttpServletRequest request) {
        if(!"GET".equals(request.getMethod()))return;
        String path=request.getRequestURI().substring(request.getContextPath().length());
        String target=path;
        if((path.equals("/account/conversations")||path.equals("/account/orders"))&&request.getParameter("page")!=null)target+="?page="+request.getParameter("page");
        if(safe(target)!=null)remember(request,target);
    }
    public static String target(HttpServletRequest request) {
        var session=request.getSession(false);return session==null?null:safe((String)session.getAttribute(KEY));
    }
    public static String consume(HttpServletRequest request) {
        String target=target(request);var session=request.getSession(false);if(session!=null)session.removeAttribute(KEY);return target;
    }
    public static String loginAfterChange(String target) {
        return "/auth/login?changed"+(safe(target)==null?"":"&next="+URLEncoder.encode(safe(target),StandardCharsets.UTF_8));
    }
    public static boolean isPaymentResult(String target) {
        return target!=null&&target.endsWith("/payment-result")&&safe(target)!=null;
    }
    public static void authenticationRequired(HttpServletRequest request,HttpServletResponse response)throws IOException {
        rememberGet(request);
        String path=request.getRequestURI().substring(request.getContextPath().length());
        if("GET".equals(request.getMethod())&&isPaymentResult(path)){
            response.sendRedirect(request.getContextPath()+"/auth/login");
        }else{
            response.sendError(HttpServletResponse.SC_UNAUTHORIZED);
        }
    }
}
