package thesis.webplatform.config;

import java.io.IOException;
import java.util.*;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpServletRequest;
import tools.jackson.databind.ObjectMapper;

public final class ApiResponses {
    private static final ObjectMapper JSON=new ObjectMapper();
    private ApiResponses() {}
    public static boolean isApi(HttpServletRequest request) { return request.getRequestURI().startsWith(request.getContextPath()+"/api/"); }
    public static Map<String,Object> success(Object data) { return Map.of("data",data,"request_id",UUID.randomUUID().toString()); }
    public static Map<String,Object> success(Object data,String requestId) { return Map.of("data",data,"request_id",requestId); }
    public static Map<String,Object> error(String code,String message) {
        return Map.of("error",Map.of("code",code,"message",message),"request_id",UUID.randomUUID().toString());
    }
    public static void writeError(HttpServletResponse response,int status,String code,String message) throws IOException {
        response.setStatus(status); response.setContentType("application/json"); response.setCharacterEncoding("UTF-8");
        response.getWriter().write(JSON.writeValueAsString(error(code,message)));
    }
}
