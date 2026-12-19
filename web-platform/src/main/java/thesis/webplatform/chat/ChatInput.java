package thesis.webplatform.chat;

import java.util.UUID;
import tools.jackson.databind.JsonNode;

/** Browser input only; ownership, AI binding and catalog version come from the server. */
public record ChatInput(String clientTurnId,String message) {
    public ChatInput {
        try {
            if(clientTurnId==null||!UUID.fromString(clientTurnId).toString().equals(clientTurnId))throw invalid();
        } catch(IllegalArgumentException e){throw invalid();}
        message=normalize(message);
    }
    public static ChatInput from(JsonNode body){
        if(body==null||!body.isObject()||body.size()!=2||!body.path("client_turn_id").isString()||!body.path("message").isString())throw invalid();
        return new ChatInput(body.path("client_turn_id").asString(),body.path("message").asString());
    }
    private static String normalize(String value){
        if(value==null)throw invalid();
        for(int i=0;i<value.length();i++){
            char c=value.charAt(i);
            if(c==0||Character.isLowSurrogate(c))throw invalid();
            if(Character.isHighSurrogate(c)&&(i+1>=value.length()||!Character.isLowSurrogate(value.charAt(++i))))throw invalid();
        }
        int start=0,end=value.length();
        while(start<end&&whitespace(value.codePointAt(start)))start+=Character.charCount(value.codePointAt(start));
        while(end>start&&whitespace(value.codePointBefore(end)))end-=Character.charCount(value.codePointBefore(end));
        String message=value.substring(start,end);
        int length=message.codePointCount(0,message.length());
        if(length==0||length>2000)throw invalid();
        return message;
    }
    // Include Unicode space characters/NEL that Python str.strip also removes.
    private static boolean whitespace(int point){return Character.isWhitespace(point)||Character.isSpaceChar(point)||point==0x85;}
    private static ChatRequestException invalid(){return new ChatRequestException(422,"INVALID_CHAT_INPUT","Tin nhắn cần 1–2.000 ký tự và mã lượt hợp lệ.");}
    @Override public String toString(){return "ChatInput[redacted]";}
}
