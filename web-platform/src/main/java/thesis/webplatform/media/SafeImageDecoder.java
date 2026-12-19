package thesis.webplatform.media;

import java.awt.image.BufferedImage;
import java.io.*;
import java.util.*;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.zip.CRC32;
import javax.imageio.*;
import javax.imageio.stream.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

@Component
public final class SafeImageDecoder {
    public static final int MAX_BYTES=5*1024*1024,MAX_EDGE=8192;
    public static final long MAX_PIXELS=16_000_000;
    public record CleanImage(byte[] bytes,String contentType,String extension,int width,int height){}
    private final Semaphore slots;
    @Autowired public SafeImageDecoder(){this(new Semaphore(1));}
    SafeImageDecoder(Semaphore slots){this.slots=slots;}
    public CleanImage clean(InputStream input,String contentType) {
        if(!Set.of("image/jpeg","image/png").contains(contentType==null?"":contentType))throw invalid();
        if(!slots.tryAcquire())throw new MediaException(503,"MEDIA_RESOURCE_BUSY");
        try{
            byte[] bytes=input.readNBytes(MAX_BYTES+1);if(bytes.length>MAX_BYTES)throw new MediaException(413,"MEDIA_TOO_LARGE");if(bytes.length<8)throw invalid();
            boolean png=Arrays.equals(Arrays.copyOf(bytes,8),new byte[]{(byte)137,80,78,71,13,10,26,10});
            boolean jpeg=bytes[0]==(byte)255&&bytes[1]==(byte)216&&bytes[2]==(byte)255;
            if(png!=contentType.equals("image/png")||jpeg!=contentType.equals("image/jpeg"))throw invalid();
            if(png)checkPng(bytes);
            // Explicit memory cache avoids ImageIO's default disk cache and filesystem paths from input.
            try(var stream=new MemoryCacheImageInputStream(new ByteArrayInputStream(bytes))){
                var readers=ImageIO.getImageReaders(stream);if(!readers.hasNext())throw invalid();ImageReader reader=readers.next();
                BufferedImage decoded=null,clean=null;
                try{
                    reader.setInput(stream,false,true);String format=reader.getFormatName();if(!(png?format.equalsIgnoreCase("png"):format.equalsIgnoreCase("jpeg")))throw invalid();
                    int width=reader.getWidth(0),height=reader.getHeight(0);dimensions(width,height);if(reader.getNumImages(true)!=1)throw invalid();
                    var warned=new AtomicBoolean();reader.addIIOReadWarningListener((source,warning)->warned.set(true));decoded=reader.read(0);if(decoded==null||warned.get()||decoded.getWidth()!=width||decoded.getHeight()!=height)throw invalid();
                    clean=new BufferedImage(width,height,png?BufferedImage.TYPE_INT_ARGB:BufferedImage.TYPE_INT_RGB);var graphics=clean.createGraphics();try{graphics.drawImage(decoded,0,0,null);}finally{graphics.dispose();}
                    var output=new LimitedOutput();try(var imageOutput=new MemoryCacheImageOutputStream(output)){
                        var writers=ImageIO.getImageWritersByFormatName(png?"png":"jpeg");if(!writers.hasNext())throw new MediaException(503,"MEDIA_ENCODER_UNAVAILABLE");ImageWriter writer=writers.next();
                        try{writer.setOutput(imageOutput);writer.write(null,new IIOImage(clean,null,null),writer.getDefaultWriteParam());imageOutput.flush();}finally{writer.dispose();}
                    }
                    return new CleanImage(output.bytes(),contentType,png?"png":"jpg",width,height);
                }finally{reader.dispose();if(decoded!=null)decoded.flush();if(clean!=null)clean.flush();}
            }
        }catch(MediaException e){throw e;}catch(IOException|IllegalArgumentException e){throw invalid();}
        finally{slots.release();}
    }
    static void dimensions(int width,int height){if(width<=0||height<=0||width>MAX_EDGE||height>MAX_EDGE||(long)width*height>MAX_PIXELS)throw new MediaException(422,"MEDIA_PIXEL_LIMIT");}
    private static MediaException invalid(){return new MediaException(422,"MEDIA_INVALID_IMAGE");}
    private static void checkPng(byte[] bytes){
        int position=8;boolean header=false,data=false,end=false;
        while(position+12<=bytes.length){
            long length=uint(bytes,position);if(length>MAX_BYTES||position+12L+length>bytes.length)throw invalid();int size=(int)length;
            String type=new String(bytes,position+4,4,java.nio.charset.StandardCharsets.US_ASCII);if(!type.matches("[A-Za-z]{4}"))throw invalid();
            var crc=new CRC32();crc.update(bytes,position+4,4+size);if(crc.getValue()!=uint(bytes,position+8+size))throw invalid();
            if(!header){if(!type.equals("IHDR")||size!=13)throw invalid();dimensions((int)uint(bytes,position+8),(int)uint(bytes,position+12));header=true;}
            else if(type.equals("IHDR"))throw invalid();
            if(Set.of("acTL","fcTL","fdAT").contains(type))throw invalid();
            if(type.equals("IDAT"))data=true;
            position+=size+12;if(type.equals("IEND")){if(size!=0||!data)throw invalid();end=true;break;}
        }
        if(!end)throw invalid(); // Trailing bytes, if any, are stripped by clean re-encoding.
    }
    private static long uint(byte[] data,int at){return ((data[at]&255L)<<24)|((data[at+1]&255L)<<16)|((data[at+2]&255L)<<8)|(data[at+3]&255L);}
    private static final class LimitedOutput extends OutputStream {
        private final ByteArrayOutputStream output=new ByteArrayOutputStream();
        public void write(int value){limit(1);output.write(value);}
        public void write(byte[] values,int offset,int count){limit(count);output.write(values,offset,count);}
        private void limit(int count){if(output.size()+(long)count>MAX_BYTES)throw new MediaException(413,"MEDIA_ENCODED_TOO_LARGE");}
        byte[] bytes(){return output.toByteArray();}
    }
}
