package thesis.webplatform.media;

import java.util.Map;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.DataAccessException;
import org.springframework.http.*;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.*;
import org.springframework.web.multipart.support.MissingServletRequestPartException;
import thesis.webplatform.account.AccountPrincipal;
import thesis.webplatform.config.ApiResponses;

@Controller
@ConditionalOnProperty(name="thesis.media.enabled",havingValue="true")
public class MediaController {
    private final MediaService media;
    private final MediaMetadataService metadata;
    public MediaController(MediaService media,MediaMetadataService metadata){this.media=media;this.metadata=metadata;}
    @GetMapping("/admin/media") public String form(@AuthenticationPrincipal AccountPrincipal actor){metadata.authorize(actor);return "admin/media";}
    @GetMapping("/api/admin/media") @ResponseBody
    public ResponseEntity<Map<String,Object>> list(@AuthenticationPrincipal AccountPrincipal actor,@RequestParam Map<String,String> input){
        if(!java.util.Set.of("page","size").containsAll(input.keySet()))throw new MediaException(422,"MEDIA_INVALID_FILTER");
        try{
            for(String value:input.values())if(!value.matches("[0-9]{1,10}"))throw new NumberFormatException();
            return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponses.success(metadata.list(actor,Integer.parseInt(input.getOrDefault("page","0")),Integer.parseInt(input.getOrDefault("size","20")))));
        }catch(NumberFormatException e){throw new MediaException(422,"MEDIA_INVALID_FILTER");}
    }
    @PostMapping(path="/api/admin/media",consumes=MediaType.MULTIPART_FORM_DATA_VALUE) @ResponseBody
    public ResponseEntity<Map<String,Object>> upload(@AuthenticationPrincipal AccountPrincipal actor,@RequestPart("file") MultipartFile file,MultipartHttpServletRequest request){
        if(request.getMultiFileMap().size()!=1||request.getFiles("file").size()!=1)throw new MediaException(422,"MEDIA_ONE_FILE_REQUIRED");
        return ResponseEntity.status(201).body(ApiResponses.success(media.upload(actor,file)));
    }
    @GetMapping("/api/admin/media/{id}") @ResponseBody public ResponseEntity<byte[]> preview(@PathVariable String id,@AuthenticationPrincipal AccountPrincipal actor){return image(media.content(id,actor,true));}
    @GetMapping("/media/{id}") @ResponseBody public ResponseEntity<byte[]> image(@PathVariable String id){return image(media.content(id,null,false));}
    private static ResponseEntity<byte[]> image(MediaService.Content content){return ResponseEntity.ok().contentType(MediaType.parseMediaType(content.type())).cacheControl(CacheControl.noStore()).header("X-Content-Type-Options","nosniff").header("Content-Security-Policy","default-src 'none'; sandbox").header("Referrer-Policy","no-referrer").body(content.bytes());}
    @ExceptionHandler({MediaException.class,DataAccessException.class,MissingServletRequestPartException.class})
    public Object error(Exception error,HttpServletRequest request){
        int status=503;String code="MEDIA_SERVICE_UNAVAILABLE";
        if(error instanceof MediaException e){status=e.status();code=e.code();}else if(error instanceof MissingServletRequestPartException){status=422;code="MEDIA_ONE_FILE_REQUIRED";}
        String message=switch(status){case 401->"Phiên đăng nhập đã hết hiệu lực. Vui lòng đăng nhập lại.";case 403->"Bạn không có quyền quản lý ảnh sản phẩm.";case 404->"Không tìm thấy ảnh đang được phép xem.";case 413->"Ảnh vượt giới hạn 5 MiB. Hãy chọn ảnh nhỏ hơn.";case 422->"Ảnh chưa hợp lệ. Chọn một ảnh JPEG/PNG, mỗi cạnh tối đa8192pixel và tổng tối đa16triệu pixel.";case 409->"Chưa thể lưu ảnh này. Vui lòng thử lại.";default->"Chưa thể xử lý ảnh lúc này. Vui lòng thử lại sau.";};
        if("/admin/media".equals(request.getRequestURI())){
            var page=new org.springframework.web.servlet.ModelAndView("admin/error");page.setStatus(HttpStatus.valueOf(status));
            page.addObject("status",status);page.addObject("message",message);page.addObject("returnUrl","/admin/media");page.addObject("returnLabel","Tải lại kho ảnh");return page;
        }
        return ResponseEntity.status(status).cacheControl(CacheControl.noStore()).body(ApiResponses.error(code,message));
    }
}
