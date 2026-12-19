package thesis.webplatform.chat;

import jakarta.servlet.http.HttpServletRequest;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.util.HexFormat;
import thesis.webplatform.account.AccountPrincipal;

/** Server-created ownership only. Never deserialize this type from browser JSON. */
public record ChatOwner(AccountPrincipal account,String guestHash) {
    private static final String ATTRIBUTE=ChatOwner.class.getName()+".guestNonce";
    private static final SecureRandom RANDOM=new SecureRandom();
    public ChatOwner {
        if((account==null)==(guestHash==null)||guestHash!=null&&!guestHash.matches("[0-9a-f]{64}"))throw new IllegalArgumentException("Invalid server chat owner.");
    }
    public static ChatOwner from(AccountPrincipal account,HttpServletRequest request,boolean createGuest){
        // Authentication takes precedence even if fixation protection retained a former guest attribute.
        if(account!=null)return new ChatOwner(account,null);
        try{
            var session=request.getSession(createGuest);if(session==null)throw missing();
            String nonce;
            synchronized(session){
                var value=session.getAttribute(ATTRIBUTE);
                if(value==null&&createGuest){byte[] bytes=new byte[32];RANDOM.nextBytes(bytes);value=HexFormat.of().formatHex(bytes);session.setAttribute(ATTRIBUTE,value);}
                if(!(value instanceof String text)||!text.matches("[0-9a-f]{64}"))throw missing();nonce=text;
            }
            return new ChatOwner(null,HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(nonce.getBytes(StandardCharsets.UTF_8))));
        }catch(IllegalStateException e){throw missing();}catch(NoSuchAlgorithmException e){throw new IllegalStateException("Required SHA-256 is unavailable.");}
    }
    static ChatRequestException missing(){return new ChatRequestException(404,"CHAT_NOT_FOUND","Không tìm thấy hội thoại trong phiên của bạn.");}
    @Override public String toString(){return "ChatOwner[redacted]";}
}
