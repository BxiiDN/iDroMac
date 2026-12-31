package dev.hayate.android;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.UUID;

/**
 * iCloud's Mail, Calendar and Contacts in the Mac's own apps. Apple lets no virtual Mac outside a Mac computer sign in to an
 * Apple Account, but these three also speak the open protocols (IMAP, CalDAV, CardDAV), with an app-specific password. A
 * configuration profile sets them up; macOS asks for the password itself when it is installed, so it is not in the file.
 *
 * The profile gets into the Mac over its own network, where the device is 10.0.2.2: one line in Terminal fetches it.
 */
final class AppleAccount {
    static final class Wish {
        /** The Apple Account's address, and the one of its iCloud Mail (or ""). */
        String account = "", mail = "";
        boolean wantsMail, wantsCalendar, wantsContacts;
    }

    private AppleAccount() {}

    static boolean isAddress(String s) {
        return s.matches("[^\\s@<>\"]+@[^\\s@<>\"]+\\.[^\\s@<>\"]+");
    }

    /** Whether the address is one that iCloud gives: the account's own is then the mail's too. */
    static boolean isICloud(String s) {
        return s.toLowerCase(Locale.ROOT).matches(".+@(icloud|me|mac)\\.com");
    }

    /** The configuration profile. */
    static String profile(Wish w) {
        StringBuilder s = new StringBuilder("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
            + "<!DOCTYPE plist PUBLIC \"-//Apple//DTD PLIST 1.0//EN\" \"http://www.apple.com/DTDs/PropertyList-1.0.dtd\">\n<plist version=\"1.0\"><dict>\n");
        text(s, "PayloadType", "Configuration");
        text(s, "PayloadIdentifier", "app.idromac.icloud");
        text(s, "PayloadUUID", id("all " + w.account));
        text(s, "PayloadDisplayName", "iCloud");
        text(s, "PayloadDescription", "iCloud Mail, Calendar and Contacts for " + w.account + ", made by iDroMac. Use an app-specific password.");
        number(s, "PayloadVersion", 1);
        s.append("<key>PayloadContent</key><array>\n");
        if (w.wantsMail) {
            // Apple's page on iCloud Mail for other mail apps: the name alone to receive, the whole address to send.
            open(s, "com.apple.mail.managed", "mail", w.mail);
            text(s, "EmailAccountType", "EmailTypeIMAP");
            text(s, "EmailAccountDescription", "iCloud");
            text(s, "EmailAddress", w.mail);
            text(s, "IncomingMailServerAuthentication", "EmailAuthPassword");
            text(s, "IncomingMailServerHostName", "imap.mail.me.com");
            number(s, "IncomingMailServerPortNumber", 993);
            yes(s, "IncomingMailServerUseSSL");
            text(s, "IncomingMailServerUsername", isICloud(w.mail) ? w.mail.substring(0, w.mail.indexOf('@')) : w.mail);
            text(s, "OutgoingMailServerAuthentication", "EmailAuthPassword");
            text(s, "OutgoingMailServerHostName", "smtp.mail.me.com");
            number(s, "OutgoingMailServerPortNumber", 587);
            yes(s, "OutgoingMailServerUseSSL");
            text(s, "OutgoingMailServerUsername", w.mail);
            yes(s, "OutgoingPasswordSameAsIncomingPassword");
            s.append("</dict>\n");
        }
        if (w.wantsCalendar) dav(s, "com.apple.caldav.account", "calendar", "CalDAV", "caldav.icloud.com", w.account);
        if (w.wantsContacts) dav(s, "com.apple.carddav.account", "contacts", "CardDAV", "contacts.icloud.com", w.account);
        return s.append("</array>\n</dict></plist>\n").toString();
    }

    private static void dav(StringBuilder s, String type, String part, String kind, String host, String account) {
        open(s, type, part, account);
        text(s, kind + "AccountDescription", "iCloud");
        text(s, kind + "HostName", host);
        number(s, kind + "Port", 443);
        yes(s, kind + "UseSSL");
        text(s, kind + "Username", account);
        s.append("</dict>\n");
    }

    private static void open(StringBuilder s, String type, String part, String who) {
        s.append("<dict>");
        text(s, "PayloadType", type);
        text(s, "PayloadIdentifier", "app.idromac.icloud." + part);
        text(s, "PayloadUUID", id(part + " " + who));
        text(s, "PayloadDisplayName", "iCloud " + part);
        number(s, "PayloadVersion", 1);
    }

    /** The same for the same account, so that installing it again replaces it. */
    private static String id(String of) {
        return UUID.nameUUIDFromBytes(("idromac " + of).getBytes(StandardCharsets.UTF_8)).toString().toUpperCase(Locale.ROOT);
    }

    private static void text(StringBuilder s, String key, String value) {
        s.append("<key>").append(key).append("</key><string>").append(value.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")).append("</string>\n");
    }

    private static void number(StringBuilder s, String key, int value) {
        s.append("<key>").append(key).append("</key><integer>").append(value).append("</integer>\n");
    }

    private static void yes(StringBuilder s, String key) {
        s.append("<key>").append(key).append("</key><true/>\n");
    }

    /** Hands the profile to the Mac, once: on the loopback, where the Mac's network leads, under a name nobody can guess. */
    static final class Handout {
        private final ServerSocket server;
        private final String path = "/" + UUID.randomUUID().toString().replace("-", "");
        private final byte[] body;
        private volatile boolean taken;

        Handout(Wish w, Runnable then) throws IOException {
            body = profile(w).getBytes(StandardCharsets.UTF_8);
            server = new ServerSocket(0, 4, InetAddress.getByAddress(new byte[] {127, 0, 0, 1}));
            Thread t = new Thread(() -> serve(then), "idromac-account");
            t.setDaemon(true);
            t.start();
        }

        /** The line for the Mac's Terminal: fetches the profile, opens it, then the page of the settings where it waits. */
        String command(int major) {
            return "curl -so /tmp/iCloud.mobileconfig http://10.0.2.2:" + server.getLocalPort() + path + " && open /tmp/iCloud.mobileconfig && sleep 3 && open "
                + (major == 12 ? "/System/Library/PreferencePanes/Profiles.prefPane" : "x-apple.systempreferences:com.apple.Profiles-Settings.extension");
        }

        boolean taken() {
            return taken;
        }

        void close() {
            try {
                server.close();
            } catch (IOException ignored) {
            }
        }

        private void serve(Runnable then) {
            while (!taken) {
                try (Socket s = server.accept()) {
                    s.setSoTimeout(5000);
                    BufferedReader in = new BufferedReader(new InputStreamReader(s.getInputStream(), StandardCharsets.ISO_8859_1));
                    String asked = in.readLine();
                    boolean right = asked != null && asked.startsWith("GET " + path + " ");
                    for (String l = asked; l != null && !l.isEmpty(); ) l = in.readLine();
                    OutputStream out = s.getOutputStream();
                    out.write(((right ? "HTTP/1.0 200 OK\r\nContent-Type: application/x-apple-aspen-config\r\nContent-Length: " + body.length : "HTTP/1.0 404 Not Found\r\nContent-Length: 0")
                        + "\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.ISO_8859_1));
                    if (right) out.write(body);
                    out.flush();
                    taken = right;
                } catch (IOException e) {
                    if (server.isClosed()) return;
                }
            }
            close();
            then.run();
        }
    }
}
