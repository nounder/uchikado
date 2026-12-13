import com.android.apksig.ApkSigner;
import com.android.apksig.KeyConfig;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.cert.X509Certificate;
import java.util.List;

/** Signs an APK (v1, v2, v3 schemes): java -cp apksig.jar Sign.java keystore.p12 password in.apk out.apk */
public class Sign {
    public static void main(String[] a) throws Exception {
        char[] password = a[1].toCharArray();
        KeyStore store = KeyStore.getInstance("PKCS12");
        try (InputStream in = new FileInputStream(a[0])) { store.load(in, password); }
        String alias = store.aliases().nextElement();
        ApkSigner.SignerConfig key = new ApkSigner.SignerConfig.Builder(alias,
                new KeyConfig.Jca((PrivateKey) store.getKey(alias, password)), List.of((X509Certificate) store.getCertificate(alias))).build();
        new ApkSigner.Builder(List.of(key)).setInputApk(new File(a[2])).setOutputApk(new File(a[3])).build().sign();
    }
}
