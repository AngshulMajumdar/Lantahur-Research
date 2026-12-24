package dev.lantahur.lab;

import javax.net.ssl.*;
import java.net.*;
import java.nio.file.*;
import java.io.*;
import java.security.*;
import java.security.cert.Certificate;
import java.util.*;

public final class TransferTest {
    static final byte[] data = new byte[1024*540+749];
    static final class Server implements GemmaTransfer.Network {
        int code=206, requests;
        long offset, total=data.length;
        boolean broken, cancel, mismatch, tamper;
        String redirect;
        public boolean stopped(){return cancel;}
        public HttpsURLConnection open(URL url) {
            requests++;
            return new HttpsURLConnection(url){
                public void connect() {}
                public boolean usingProxy(){return false;}
                public void disconnect() {}
                public Certificate[] getLocalCertificates(){return null;}
                public Certificate[] getServerCertificates(){return null;}
                public String getCipherSuite(){return "fixture";}
                public int getResponseCode() {
                    String h=getRequestProperty("Range");
                    offset=Long.parseLong(h.substring(6,h.indexOf('-')));
                    check("identity".equals(getRequestProperty("Accept-Encoding")));
                    check(!getInstanceFollowRedirects());
                    return code;
                }
                public String getHeaderField(String name) {
                    if ("Location".equals(name)) return redirect;
                    if ("Content-Range".equals(name)) return "bytes "+(mismatch?7:offset)+"-"+(total-1)+"/"+total;
                    return null;
                }
                public long getContentLengthLong(){return total-offset;}
                public InputStream getInputStream(){
                    byte[] body=Arrays.copyOfRange(data,(int)offset,broken?93331:data.length);
                    if (tamper) body[0]^=1;
                    return new ByteArrayInputStream(body);
                }
            };
        }
    }
    static void check(boolean b){if(!b) throw new AssertionError();}
    static void fail(GemmaTransfer t,Class<?> expected) throws Exception {
        try { t.install(); throw new AssertionError("accepted"); }
        catch(IOException e){if(!expected.isInstance(e))throw e;}
    }
    public static void main(String... args) throws Exception {
        new Random(91).nextBytes(data);
        String hash=HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
        File dir=Files.createTempDirectory("setup-test").toFile();
        File f=new File(dir,"model"),p=new File(dir,"model.part");
        Server s=new Server();
        GemmaTransfer t=new GemmaTransfer(s,f,data.length,hash);
        s.broken=true;
        fail(t,EOFException.class);
        check(!f.exists() && p.length()==93331);
        s.broken=false;
        for(int code:new int[]{200,403,416,429,503}) {
            s.code=code;fail(t,IOException.class);
            check(!f.exists() && p.length()==93331);
        }
        s.code=206;s.mismatch=true;fail(t,IOException.class);
        check(!f.exists() && p.length()==93331);
        s.mismatch=false;s.cancel=true;fail(t,InterruptedIOException.class);
        s.cancel=false;t.install();
        check(s.offset==93331 && Arrays.equals(Files.readAllBytes(f.toPath()),data) && !p.exists());
        int before=s.requests;t.install();check(s.requests==before);
        System.out.println("PASS interrupted stream, cancelled job, ignored and incorrect ranges, HTTP errors, byte-exact resume and no second download");
        check(f.delete());
        s.tamper=true;fail(t,GemmaTransfer.Invalid.class);
        check(!f.exists()&&!p.exists());
        s.tamper=false;
        Files.write(p.toPath(),data);before=s.requests;t.install();
        check(s.requests==before && f.isFile() && !p.exists());
        check(f.delete());
        Files.write(p.toPath(),new byte[data.length+5]);t.install();
        check(s.offset==0 && f.delete() && !p.exists());
        fail(new GemmaTransfer(s,f,dir.getUsableSpace()+1,hash),GemmaTransfer.Full.class);
        check(!f.exists() && !p.exists());
        System.out.println("PASS bad digest purged, completed partial verified offline, oversized partial reset and insufficient storage");
        s.code=302;
        for(String url:List.of("http://huggingface.co/file","https://hf.co.example.org/","https://a.hf.co:1443/","https://foo@huggingface.co/file","https://example.org/file")) {
            s.redirect=url;before=s.requests;fail(t,IOException.class);check(s.requests==before+1);
        }
        s.redirect="/loop";before=s.requests;fail(t,IOException.class);check(s.requests==before+6);
        check(!f.exists()&&!p.exists() && dir.delete());
        System.out.println("PASS unsafe redirects rejected, redirect loop bounded");
    }
}
