package qupath.ext.ciconfluence;

import java.io.*;
import java.nio.ByteBuffer;
import java.nio.file.*;
import java.util.zip.*;

/** Stream scan lines into a grayscale PNG. Publish only after a complete frame. */
final class MaskWriter implements AutoCloseable {
    private final Path path,temp;
    private final DataOutputStream out;
    private final DeflaterOutputStream compressed;
    private final int width;
    private int remaining;
    MaskWriter(Path path,int width,int height)throws IOException{
        this.path=path;
        this.width=width;
        remaining=height;
        temp=Files.createTempFile(path.toAbsolutePath().getParent(),".mask-",".part");
        out=new DataOutputStream(new BufferedOutputStream(Files.newOutputStream(temp)));
        try{
            out.writeLong(0x89504E470D0A1A0AL);
            chunk("IHDR",ByteBuffer.allocate(13).putInt(width).putInt(height).put((byte)8).array(),0,13);
            compressed=new DeflaterOutputStream(new OutputStream(){
                @Override public void write(int b)throws IOException{write(new byte[]{(byte)b});}
                @Override public void write(byte[] b,int off,int len)throws IOException{chunk("IDAT",b,off,len);}
            });
        }catch(IOException e){out.close(); Files.deleteIfExists(temp);throw e;}
    }
    private void chunk(String tag,byte[] buf,int off,int len)throws IOException{
        var type=tag.getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        var crc=new CRC32();
        crc.update(type);crc.update(buf,off,len);
        out.writeInt(len);out.write(type);out.write(buf,off,len);out.writeInt((int)crc.getValue());
    }
    void rows(byte[] data)throws IOException{
        for(int i=0;i<data.length;i+=width){
            compressed.write(0);
            compressed.write(data,i,width);
            remaining--;
        }
    }
    void finish()throws IOException{
        if(remaining!=0)throw new IOException("Incomplete mask");
        compressed.finish();
        chunk("IEND",new byte[0],0,0);
        out.close();
        Files.move(temp,path,StandardCopyOption.REPLACE_EXISTING);
    }
    @Override public void close()throws IOException{
        try{compressed.close();}finally{try{out.close();}finally{Files.deleteIfExists(temp);}}
    }
}
