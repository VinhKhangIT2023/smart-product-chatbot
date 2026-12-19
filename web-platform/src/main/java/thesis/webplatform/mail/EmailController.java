package thesis.webplatform.mail;

import jakarta.servlet.http.*;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.*;
import thesis.webplatform.account.AccountInputException;

@Controller
public class EmailController {
    private final EmailService email;
    private final GuestMailThrottle throttle;
    public EmailController(EmailService email,GuestMailThrottle throttle) { this.email=email; this.throttle=throttle; }

    @GetMapping({"/auth/password/forgot","/auth/email/resend-verification"})
    String requestForm(HttpServletRequest request,Model model,HttpServletResponse response) {
        privacy(response); model.addAttribute("reset",request.getRequestURI().endsWith("/forgot"));
        return "account/email-request";
    }
    @PostMapping({"/auth/password/forgot","/auth/email/resend-verification"})
    String request(@RequestParam(required=false) String email,HttpServletRequest request,Model model,HttpServletResponse response) {
        privacy(response);
        boolean reset=request.getRequestURI().endsWith("/forgot"); model.addAttribute("reset",reset);
        if(email!=null&&email.length()<=254&&!email.chars().anyMatch(Character::isISOControl))model.addAttribute("formEmail",email);
        if (!throttle.allow(request.getRemoteAddr())) {
            response.setStatus(429); model.addAttribute("notice","Bạn đã gửi nhiều yêu cầu. Vui lòng thử lại sau.");
            return "account/email-request";
        }
        try {
            this.email.request(email,reset ? TokenPurpose.RESET_PASSWORD : TokenPurpose.VERIFY_EMAIL);
            model.addAttribute("accepted",true);
        } catch (AccountInputException e) {
            response.setStatus(422); model.addAttribute("errors",e.fields());
        } catch (org.springframework.dao.DataAccessException e) {
            response.setStatus(503); model.addAttribute("notice","Chưa thể xử lý yêu cầu. Vui lòng thử lại sau.");
        }
        return "account/email-request";
    }
    @GetMapping({"/auth/email/verify","/auth/password/reset"})
    String tokenForm(@RequestParam(required=false) String token,HttpServletRequest request,Model model,HttpServletResponse response) {
        privacy(response);
        boolean reset=request.getRequestURI().endsWith("/reset"); model.addAttribute("reset",reset);
        if (!email.isValid(token,reset ? TokenPurpose.RESET_PASSWORD : TokenPurpose.VERIFY_EMAIL)) {
            response.setStatus(422); model.addAttribute("invalid",true);
        } else model.addAttribute("token",token);
        return "account/email-token";
    }
    @PostMapping({"/auth/email/verify","/auth/password/reset"})
    String consume(@RequestParam(required=false) String token,
                   @RequestParam(name="new_password",required=false) String password,
                   @RequestParam(required=false) String confirmation,
                   HttpServletRequest request,Model model,HttpServletResponse response) {
        privacy(response);
        boolean reset=request.getRequestURI().endsWith("/reset"); model.addAttribute("reset",reset);
        try {
            if (reset) email.reset(token,password,confirmation); else email.verify(token);
            // There is no automatic login. Reset also invalidates the caller's old session immediately.
            var session=request.getSession(false); if (session!=null) session.invalidate();
            org.springframework.security.core.context.SecurityContextHolder.clearContext();
            model.addAttribute("done",true);
        } catch (InvalidEmailTokenException e) {
            response.setStatus(422); model.addAttribute("invalid",true);
        } catch (AccountInputException e) {
            response.setStatus(422); model.addAttribute("errors",e.fields());
            // Echo only a valid token, never password/confirmation or an arbitrary request map.
            if (email.isValid(token,TokenPurpose.RESET_PASSWORD)) model.addAttribute("token",token);
            else model.addAttribute("invalid",true);
        } catch (org.springframework.dao.DataAccessException e) {
            response.setStatus(503); model.addAttribute("notice","Chưa thể xử lý yêu cầu. Vui lòng thử lại sau.");
        }
        return "account/email-token";
    }
    private void privacy(HttpServletResponse response) {
        response.setHeader("Cache-Control","no-store");
        response.setHeader("Referrer-Policy","no-referrer");
    }
}
