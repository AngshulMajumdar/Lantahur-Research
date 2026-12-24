package dev.lantahur.lab;
import java.io.*;
import java.net.*;
import javax.net.ssl.HttpsURLConnection;
public final class LiveDownload {
    public static void main(String[] args) throws Exception {
        File f=new File(args[0]).getAbsoluteFile(), p=new File(f+".part");
        long stopAt=Long.parseLong(args[1]);
        GemmaTransfer.Network n=new GemmaTransfer.Network(){
            public HttpsURLConnection open(URL u) throws IOException {
                if (u.getHost().equals("huggingface.co")) System.out.println("GET offset "+p.length());
                return (HttpsURLConnection)u.openConnection();
            }
            public boolean stopped() { return stopAt>0 && p.length()>=stopAt; }
        };
        try {
            new GemmaTransfer(n,f,3486040064L,"5fe10535721076d52470ace26f54952b1648fbbaf5e56f707e5432a74dc5bd1d").install();
            if(stopAt>0 || !f.isFile() || f.length()!=3486040064L || p.exists()) throw new AssertionError();
            System.out.println("PASS full E4B published at expected size");
        } catch(InterruptedIOException e) {
            if(stopAt<=0 || p.length()<stopAt || f.exists()) throw e;
            System.out.println("PASS interrupted at "+p.length()+" bytes, no incomplete file published");
        }
    }
}
