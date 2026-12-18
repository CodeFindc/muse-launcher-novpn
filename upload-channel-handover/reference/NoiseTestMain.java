import com.seekstars.muselauncher.NoiseXX;
import java.io.*;
public class NoiseTestMain {
  public static void main(String[] a) throws Exception {
    NoiseXX xx=new NoiseXX(); xx.initialize();
    byte[] m1=xx.writeMessage1(NoiseXX.randomBytes(34));
    System.out.println(java.util.HexFormat.of().formatHex(m1));
    BufferedReader br=new BufferedReader(new InputStreamReader(System.in));
    String m2=br.readLine(); if(m2==null) return;
    byte[] p2=xx.readMessage2(java.util.HexFormat.of().parseHex(m2));
    System.out.println("p2="+new String(p2));
    byte[] m3=xx.writeMessage3(new byte[0]);
    System.out.println(java.util.HexFormat.of().formatHex(m3));
    System.out.println("done");
  }
}
