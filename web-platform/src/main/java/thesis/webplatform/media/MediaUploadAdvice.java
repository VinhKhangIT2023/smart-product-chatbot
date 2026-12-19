package thesis.webplatform.media;

import java.util.Map;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MaxUploadSizeExceededException;
import thesis.webplatform.config.ApiResponses;

/** Multipart limits can reject a request before a controller is selected. */
@RestControllerAdvice
public class MediaUploadAdvice {
    @ExceptionHandler(MaxUploadSizeExceededException.class)
    public ResponseEntity<Map<String,Object>> oversized(){return ResponseEntity.status(413).body(ApiResponses.error("MEDIA_TOO_LARGE","Ảnh vượt giới hạn 5 MiB. Hãy chọn ảnh nhỏ hơn."));}
}
