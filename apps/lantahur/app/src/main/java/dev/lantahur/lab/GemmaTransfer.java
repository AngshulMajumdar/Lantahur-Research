package dev.lantahur.lab;

import java.io.*;
import java.net.*;
import java.nio.file.*;
import java.security.*;
import java.util.Locale;
import javax.net.ssl.HttpsURLConnection;

/** A single writer streams into private storage. The engine sees only verified files. */
final class GemmaTransfer {
    static final String SOURCE = "https://huggingface.co/litert-community/gemma-4-E4B-it-litert-lm/resolve/"
        + "b36a48015f01c40eb6f973fc4dd3b7e67d1f734e/gemma-4-E4B-it.litertlm";
    static final long RESERVE = 512L*1024*1024;
    static final long CHUNK = 64L*1024*1024;
    interface Network {
        HttpsURLConnection open(URL u) throws IOException;
        boolean stopped();
    }
    static final class Full extends IOException {}
    static final class Invalid extends IOException {}
    private final Network net;
    private final File target, part;
    private final long size;
    private final String sha;
    private final byte[] buffer = new byte[128*1024];
    GemmaTransfer(Network network, File output, long length, String digest) {
        net = network; target = output; part = new File(output.getPath()+".part");
        size = length; sha = digest;
    }
    static boolean allowed(URL u) {
        String h = u.getHost().toLowerCase(Locale.ROOT);
        return u.getProtocol().equals("https") && u.getUserInfo()==null
            && (u.getPort()==-1 || u.getPort()==443)
            && (h.equals("huggingface.co") || h.endsWith(".huggingface.co") || h.endsWith(".hf.co"));
    }
    private void active() throws IOException {
        if (net.stopped() || Thread.currentThread().isInterrupted()) throw new InterruptedIOException();
    }
    private void range(long start, long end) throws IOException {
        URL u = new URL(SOURCE);
        for (int hop=0;hop<=5;hop++) {
            active();
            if (!allowed(u)) throw new IOException("unexpected host");
            HttpsURLConnection c = net.open(u);
            try {
                c.setInstanceFollowRedirects(false);
                c.setConnectTimeout(15000); c.setReadTimeout(45000);
                c.setUseCaches(false);
                c.setRequestProperty("Accept-Encoding","identity");
                c.setRequestProperty("Range","bytes="+start+"-"+end);
                int code=c.getResponseCode();
                if (code==301 || code==302 || code==303 || code==307 || code==308) {
                    String next=c.getHeaderField("Location");
                    if (next==null) throw new IOException("redirect");
                    u=new URL(u,next);
                    continue;
                }
                if (code!=206 || !("bytes "+start+"-"+end+"/"+size).equals(c.getHeaderField("Content-Range"))
                    || (c.getContentLengthLong()>=0 && c.getContentLengthLong()!=end-start+1))
                    throw new IOException("range rejected "+code);
                try (InputStream in=c.getInputStream(); FileOutputStream out=new FileOutputStream(part,true)) {
                    if (out.getChannel().size()!=start) throw new IOException("offset changed");
                    long left=end-start+1;
                    while (left>0) {
                        active();
                        int n=in.read(buffer,0,(int)Math.min(buffer.length,left));
                        if (n<1) throw new EOFException();
                        active();
                        out.write(buffer,0,n);
                        left-=n;
                    }
                    out.getFD().sync();
                }
                return;
            } finally { c.disconnect(); }
        }
        throw new IOException("too many redirects");
    }
    void install() throws IOException {
        active();
        if (target.isFile() && target.length()==size) return;
        if (part.length()>size) Files.delete(part.toPath());
        while (part.length()<size) {
            active();
            long pos=part.length();
            if (target.getParentFile().getUsableSpace()<size-pos+RESERVE) throw new Full();
            range(pos,Math.min(size,pos+CHUNK)-1);
        }
        MessageDigest md;
        try { md=MessageDigest.getInstance("SHA-256"); }
        catch (NoSuchAlgorithmException e) {throw new AssertionError(e);}
        try (InputStream in=new FileInputStream(part)) {
            int n;
            while ((n=in.read(buffer))!=-1) { active(); md.update(buffer,0,n); }
        }
        StringBuilder got=new StringBuilder();
        for(byte b:md.digest()) got.append(String.format(Locale.ROOT,"%02x",b&255));
        if (part.length()!=size || !sha.contentEquals(got)) {
            Files.delete(part.toPath());
            throw new Invalid();
        }
        active();
        Files.move(part.toPath(),target.toPath(),StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);
    }
}
