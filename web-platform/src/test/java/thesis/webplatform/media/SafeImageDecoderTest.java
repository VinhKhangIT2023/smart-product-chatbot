package thesis.webplatform.media;

import java.awt.Color;
import java.awt.image.BufferedImage;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import java.util.zip.CRC32;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;

public class SafeImageDecoderTest {
    public static byte[] image(String format) throws Exception {
        var image=new BufferedImage(16,12,format.equals("png")?BufferedImage.TYPE_INT_ARGB:BufferedImage.TYPE_INT_RGB);var graphics=image.createGraphics();graphics.setColor(Color.RED);graphics.fillRect(0,0,16,12);graphics.dispose();var bytes=new ByteArrayOutputStream();assertThat(ImageIO.write(image,format,bytes)).isTrue();image.flush();return bytes.toByteArray();
    }
    public static byte[] pngChunk(String type,byte[] data) throws Exception {
        var output=new ByteArrayOutputStream();var stream=new DataOutputStream(output);byte[] kind=type.getBytes(StandardCharsets.US_ASCII);stream.writeInt(data.length);stream.write(kind);stream.write(data);var crc=new CRC32();crc.update(kind);crc.update(data);stream.writeInt((int)crc.getValue());return output.toByteArray();
    }
    private static byte[] afterHeader(byte[] png,String type,byte[] data) throws Exception {var output=new ByteArrayOutputStream();output.write(png,0,33);output.write(pngChunk(type,data));output.write(png,33,png.length-33);return output.toByteArray();}
    @Test void decodesRealPngJpegAndReencodesPixelsWithoutTextMetadataOrTrailingPolyglot() throws Exception {
        var decoder=new SafeImageDecoder();for(String format:List.of("png","jpeg")){
            byte[] original=image(format);if(format.equals("png"))original=afterHeader(original,"tEXt","Comment\0private-metadata-marker".getBytes(StandardCharsets.UTF_8));
            var source=new ByteArrayOutputStream();source.write(original);source.write("<script>private-trailing-marker</script>".getBytes(StandardCharsets.UTF_8));var clean=decoder.clean(new ByteArrayInputStream(source.toByteArray()),format.equals("png")?"image/png":"image/jpeg");
            assertThat(clean.width()).isEqualTo(16);assertThat(clean.height()).isEqualTo(12);String text=new String(clean.bytes(),StandardCharsets.ISO_8859_1);assertThat(text).doesNotContain("private-metadata-marker","private-trailing-marker");var decoded=ImageIO.read(new ByteArrayInputStream(clean.bytes()));assertThat(decoded.getWidth()).isEqualTo(16);assertThat(new Color(decoded.getRGB(0,0),true).getRed()).isGreaterThan(240);decoded.flush();
        }
    }
    @Test void exactFiveMiBBoundaryAcceptsValidPixelsButOneExtraByteFails() throws Exception {
        byte[] atLimit=Arrays.copyOf(image("png"),SafeImageDecoder.MAX_BYTES);var decoder=new SafeImageDecoder();assertThat(decoder.clean(new ByteArrayInputStream(atLimit),"image/png").bytes().length).isLessThan(1024);
        assertThatThrownBy(()->decoder.clean(new ByteArrayInputStream(Arrays.copyOf(atLimit,atLimit.length+1)),"image/png")).hasMessage("MEDIA_TOO_LARGE");
    }
    @Test void rejectsCorruptCrcFakeMimeHtmlTruncationAndApng() throws Exception {
        var decoder=new SafeImageDecoder();byte[] png=image("png");assertThatThrownBy(()->decoder.clean(new ByteArrayInputStream(png),"image/jpeg")).hasMessage("MEDIA_INVALID_IMAGE");assertThatThrownBy(()->decoder.clean(new ByteArrayInputStream("<html>fake image</html>".getBytes(StandardCharsets.UTF_8)),"image/png")).hasMessage("MEDIA_INVALID_IMAGE");
        byte[] corrupt=png.clone();corrupt[29]^=1;assertThatThrownBy(()->decoder.clean(new ByteArrayInputStream(corrupt),"image/png")).hasMessage("MEDIA_INVALID_IMAGE");assertThatThrownBy(()->decoder.clean(new ByteArrayInputStream(Arrays.copyOf(png,30)),"image/png")).hasMessage("MEDIA_INVALID_IMAGE");
        byte[] animated=afterHeader(png,"acTL",new byte[8]);assertThatThrownBy(()->decoder.clean(new ByteArrayInputStream(animated),"image/png")).hasMessage("MEDIA_INVALID_IMAGE");
    }
    @Test void rejectsPixelBombBeforeDecodeAndAllowsDefinedDimensionBoundaries() throws Exception {
        byte[] png=image("png"),ihdr=Arrays.copyOfRange(png,16,29);var decoder=new SafeImageDecoder();
        for(int[] size:List.of(new int[]{8193,1},new int[]{4001,4000},new int[]{0,10},new int[]{Integer.MAX_VALUE,Integer.MAX_VALUE})){
            var header=new ByteArrayOutputStream();var data=new DataOutputStream(header);data.writeInt(size[0]);data.writeInt(size[1]);data.write(ihdr,8,5);var source=new ByteArrayOutputStream();source.write(png,0,8);source.write(pngChunk("IHDR",header.toByteArray()));source.write(png,33,png.length-33);assertThatThrownBy(()->decoder.clean(new ByteArrayInputStream(source.toByteArray()),"image/png")).hasMessage("MEDIA_PIXEL_LIMIT");
        }
        SafeImageDecoder.dimensions(4000,4000);SafeImageDecoder.dimensions(8192,1);
    }
    @Test void oneDecoderSlotRefusesConcurrentWorkAndIsReleasedAfterCompletionAndFailure() throws Exception {
        var decoder=new SafeImageDecoder();byte[] png=image("png");var entered=new CountDownLatch(1);var release=new CountDownLatch(1);var pool=Executors.newSingleThreadExecutor();
        try{var task=pool.submit(()->decoder.clean(new ByteArrayInputStream(png){@Override public byte[] readNBytes(int count) throws IOException {entered.countDown();try{if(!release.await(5,TimeUnit.SECONDS))throw new IllegalStateException("fixture release timeout");}catch(InterruptedException e){Thread.currentThread().interrupt();throw new IllegalStateException("fixture interrupted");}return super.readNBytes(count);}},"image/png"));assertThat(entered.await(5,TimeUnit.SECONDS)).isTrue();assertThatThrownBy(()->decoder.clean(new ByteArrayInputStream(png),"image/png")).hasMessage("MEDIA_RESOURCE_BUSY");release.countDown();assertThat(task.get(5,TimeUnit.SECONDS).width()).isEqualTo(16);assertThatThrownBy(()->decoder.clean(new ByteArrayInputStream(new byte[8]),"image/png")).hasMessage("MEDIA_INVALID_IMAGE");assertThat(decoder.clean(new ByteArrayInputStream(png),"image/png").height()).isEqualTo(12);}finally{release.countDown();pool.shutdownNow();assertThat(pool.awaitTermination(5,TimeUnit.SECONDS)).isTrue();}
    }
}
