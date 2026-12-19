package thesis.webplatform.cart;

import jakarta.servlet.http.*;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.util.*;
import org.springframework.http.ResponseCookie;

public final class CartCookie {
    public static final String NAME="THESIS_CART";
    private static final SecureRandom RANDOM=new SecureRandom();
    private CartCookie() {}
    public static String readHash(HttpServletRequest request) {
        String raw=null;
        if(request.getCookies()!=null)for(var cookie:request.getCookies())if(NAME.equals(cookie.getName())){if(raw!=null)return null;raw=cookie.getValue();}
        if(raw==null||!raw.matches("[A-Za-z0-9_-]{43}"))return null;
        try{byte[] bytes=Base64.getUrlDecoder().decode(raw);if(bytes.length!=32||!Base64.getUrlEncoder().withoutPadding().encodeToString(bytes).equals(raw))return null;}
        catch(IllegalArgumentException e){return null;}
        return hash(raw);
    }
    public static String issue(HttpServletRequest request,HttpServletResponse response) {
        byte[] bytes=new byte[32];RANDOM.nextBytes(bytes);String raw=Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        write(request,response,raw,604800);return hash(raw);
    }
    public static void renew(HttpServletRequest request,HttpServletResponse response){
        if(readHash(request)!=null)for(var c:request.getCookies())if(NAME.equals(c.getName()))write(request,response,c.getValue(),604800);
    }
    public static void clear(HttpServletRequest request,HttpServletResponse response){write(request,response,"",0);}
    private static void write(HttpServletRequest request,HttpServletResponse response,String raw,long age){response.addHeader("Set-Cookie",ResponseCookie.from(NAME,raw).path("/").httpOnly(true).secure(request.isSecure()).sameSite("Lax").maxAge(age).build().toString());}
    private static String hash(String raw){try{return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(raw.getBytes(StandardCharsets.US_ASCII)));}catch(NoSuchAlgorithmException e){throw new IllegalStateException("Required SHA-256 unavailable.");}}
}
