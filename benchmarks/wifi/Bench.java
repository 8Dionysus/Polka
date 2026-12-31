import java.io.*;
import java.net.*;
import java.security.*;
import java.security.cert.*;
import java.util.*;
import javax.net.ssl.*;
public class Bench {
 static String base;
 static byte[] pinned;
 static class Response { double ms; long bytes; String hash; Response(double m,long b,String h){ms=m;bytes=b;hash=h;} }
 static String hex(byte[] b){StringBuilder s=new StringBuilder(); for(byte v:b)s.append(String.format("%02x",v&255));return s.toString();}
 static Response req(String path,boolean hash) throws Exception {
   long start=System.nanoTime(); HttpsURLConnection c=(HttpsURLConnection)new URL(base+"/v1/"+path).openConnection();
   c.setConnectTimeout(10000);c.setReadTimeout(20000);
   int status=c.getResponseCode();if(status!=200)throw new IOException("HTTP "+status+" "+path);
   byte[] buf=new byte[65536];int len;long n=0;MessageDigest d=hash?MessageDigest.getInstance("SHA-256"):null;
   try(InputStream s=c.getInputStream()){while((len=s.read(buf))!=-1){n+=len;if(d!=null)d.update(buf,0,len);}}
   return new Response((System.nanoTime()-start)/1e6,n,d!=null?hex(d.digest()):"");
 }
 static void trial(String path,int n) throws Exception {for(int i=0;i<n;i++){Response r=req(path,false);System.out.printf(Locale.US,"S %s %.3f %d%n",path,r.ms,r.bytes);}}
 public static void main(String[] args) throws Exception {
   base=args[0];String dir=args[1];int n=Integer.parseInt(args[2]);String expected=args[3];
   try(InputStream in=new FileInputStream(dir+"/server.der")){pinned=CertificateFactory.getInstance("X.509").generateCertificate(in).getEncoded();}
   KeyStore ks=KeyStore.getInstance("PKCS12");try(InputStream in=new FileInputStream(dir+"/client.p12")){ks.load(in,"ephemeral".toCharArray());}
   KeyManagerFactory km=KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());km.init(ks,"ephemeral".toCharArray());
   X509TrustManager tm=new X509TrustManager(){
    public java.security.cert.X509Certificate[] getAcceptedIssuers(){return new java.security.cert.X509Certificate[0];}
    public void checkClientTrusted(java.security.cert.X509Certificate[] x,String a)throws CertificateException{throw new CertificateException("client check unused");}
    public void checkServerTrusted(java.security.cert.X509Certificate[] x,String a)throws CertificateException{if(x.length==0||!MessageDigest.isEqual(pinned,x[0].getEncoded()))throw new CertificateException("Server certificate mismatch");x[0].checkValidity();}
   };
   SSLContext ssl=SSLContext.getInstance("TLS");ssl.init(km.getKeyManagers(),new TrustManager[]{tm},new SecureRandom());
   HttpsURLConnection.setDefaultSSLSocketFactory(ssl.getSocketFactory());HttpsURLConnection.setDefaultHostnameVerifier((h,s)->true); // exact pinned cert validated above
   trial("roots",1);
   for(String p:new String[]{"list?p=test1234","find?p=test1234&q=document-0099"}) {for(int i=0;i<5;i++)req(p,false);trial(p,n);}
   trial("thumb?p=test1234/image.png&s=320",1);trial("thumb?p=test1234/image.png&s=320",n);
   for(int i=0;i<3;i++){Response r=req("file?p=test1234/blob.bin",true);if(r.bytes!=33554432||!r.hash.equals(expected))throw new IOException("transfer mismatch");System.out.printf(Locale.US,"T %.3f %d %s%n",r.ms,r.bytes,r.hash);}
 }
}
