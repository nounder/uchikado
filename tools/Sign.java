import com.android.apksig.ApkSigner;
import com.android.apksig.KeyConfig;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.cert.X509Certificate;
import java.util.List;

/** Signs an APK (v1, v2, v3 schemes): java -cp apksig.jar:build/tools Sign keystore.p12 password in.apk out.apk */
public class Sign {
    public static void main(String[] a) throws Exception {
        if (a.length != 4) {
            System.err.println("usage: java -cp apksig.jar:build/tools Sign keystore.p12 password in.apk out.apk");
            System.exit(2);
        }
        sign(Path.of(a[0]), a[1], Path.of(a[2]), Path.of(a[3]));
    }

    /** Signs inApk into outApk with the first private-key entry of a PKCS12 keystore. */
    public static void sign(Path keystore, String password, Path inApk, Path outApk) throws Exception {
        char[] chars = password.toCharArray();
        KeyStore store = KeyStore.getInstance("PKCS12");
        try (InputStream in = Files.newInputStream(keystore)) { store.load(in, chars); }
        String alias = null;
        var aliases = store.aliases();
        while (aliases.hasMoreElements()) {
            String candidate = aliases.nextElement();
            if (store.isKeyEntry(candidate)) { alias = candidate; break; }
        }
        if (alias == null) throw new IllegalArgumentException("No key entry in " + keystore);
        ApkSigner.SignerConfig key = new ApkSigner.SignerConfig.Builder(alias,
                new KeyConfig.Jca((PrivateKey) store.getKey(alias, chars)), List.of((X509Certificate) store.getCertificate(alias))).build();
        new ApkSigner.Builder(List.of(key)).setInputApk(inApk.toFile()).setOutputApk(outApk.toFile()).build().sign();
    }
}
