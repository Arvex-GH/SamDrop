import com.arvex.samdrop.airdrop.AirDropEndpoint;
import com.arvex.samdrop.airdrop.AirDropServer;
import com.arvex.samdrop.airdrop.Identity;

import java.io.File;
import java.io.PrintWriter;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Runs the production AirDrop receiver (TLS + /Discover + /Ask + /Upload + cpio extraction) on a
 * desktop JVM, with a temp directory instead of MediaStore. Driven by tools/interop-test.sh, where
 * an independent Python sender acts as the iPhone.
 *
 * Args: <port> <incomingDir> [--reject]
 */
public final class InteropServer {

    private static final PrintWriter OUT = new PrintWriter(System.out, true);

    public static void main(String[] args) throws Exception {
        int port = Integer.parseInt(args[0]);
        File dir = new File(args[1]);
        final boolean reject = args.length > 2 && "--reject".equals(args[2]);
        //noinspection ResultOfMethodCallIgnored
        dir.mkdirs();

        final AtomicLong counter = new AtomicLong();

        AirDropEndpoint.Environment env = new AirDropEndpoint.Environment() {
            @Override
            public File newIncomingFile(String suggestedName) {
                String name = suggestedName.replaceAll("[^A-Za-z0-9._-]", "_");
                File f = new File(dir, name);
                if (f.exists()) f = new File(dir, counter.incrementAndGet() + "-" + name);
                return f;
            }

            @Override
            public File incomingDir() {
                return dir;
            }

            @Override
            public void onFileStored(File file, String remote) {
                OUT.println("STORED " + file.getName() + " " + file.length());
            }

            @Override
            public boolean requestConsent(String senderName, String senderModel, List<String> fileNames) {
                OUT.println("ASK " + senderName + " | " + senderModel + " | " + fileNames);
                return !reject;
            }
        };

        Identity identity = new Identity("iPhone", "iPhone16,1");
        AirDropEndpoint endpoint = new AirDropEndpoint(identity, env, new AirDropEndpoint.Events() {
            @Override
            public void onTransferReceived(List<File> files, String remote) {
                List<String> names = new ArrayList<>();
                for (File f : files) names.add(f.getName());
                OUT.println("TRANSFER " + names + " from " + remote);
            }

            @Override
            public void onLog(String message) {
                OUT.println("LOG " + message);
            }
        });

        AirDropServer server = new AirDropServer(identity, endpoint);
        int actual = server.start(port);
        OUT.println("PORT " + actual);
        Runtime.getRuntime().addShutdownHook(new Thread(server::stop));
        // Run until killed by the test script.
        Thread.sleep(120_000);
        server.stop();
        OUT.println("DONE");
    }
}
