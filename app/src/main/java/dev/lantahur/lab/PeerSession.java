package dev.lantahur.lab;

import java.io.*;
import java.security.MessageDigest;
import org.signal.libsignal.protocol.*;
import org.signal.libsignal.protocol.ecc.ECKeyPair;
import org.signal.libsignal.protocol.ecc.ECPublicKey;
import org.signal.libsignal.protocol.kem.KEMKeyPair;
import org.signal.libsignal.protocol.kem.KEMKeyType;
import org.signal.libsignal.protocol.kem.KEMPublicKey;
import org.signal.libsignal.protocol.message.*;
import org.signal.libsignal.protocol.state.*;
import org.signal.libsignal.protocol.state.impl.InMemorySignalProtocolStore;
import org.signal.libsignal.protocol.util.KeyHelper;

/** One disposable installation, one peer. Call serially. Only public keys leave the store. */
public final class PeerSession {
    private final InMemorySignalProtocolStore store;
    private final SignalProtocolAddress remote;
    private final SessionCipher cipher;
    private IdentityKey pinned;
    private boolean published;
    private static final int DEVICE = 1, ONE_TIME = 1, SIGNED = 2, PQ = 3;
    private static final int FORMAT = 1;

    public PeerSession(String peer) throws Exception {
        this(peer, IdentityKeyPair.generate(), KeyHelper.generateRegistrationId(false));
    }

    private PeerSession(String peer, IdentityKeyPair pair, int registration) {
        store = new InMemorySignalProtocolStore(pair, registration);
        remote = new SignalProtocolAddress(peer, DEVICE);
        cipher = new SessionCipher(store, remote);
    }

    // Only established one-to-one sessions are supported. Never export to the relay.
    public byte[] checkpoint() throws Exception {
        if (!established() || pinned == null) throw new IllegalStateException();
        byte[] pair = store.getIdentityKeyPair().serialize();
        byte[] record = store.loadSession(remote).serialize();
        byte[] pin = pinned.serialize();
        try {
            return java.nio.ByteBuffer.allocate(20 + pair.length + pin.length + record.length)
                .putInt(1).putInt(store.getLocalRegistrationId())
                .putInt(pair.length).put(pair).putInt(pin.length).put(pin)
                .putInt(record.length).put(record).array();
        } finally {
            java.util.Arrays.fill(pair, (byte)0);
            java.util.Arrays.fill(record, (byte)0);
        }
    }

    private static byte[] part(DataInputStream in, int limit) throws IOException {
        int n = in.readInt();
        if (n < 1 || n > limit || n > in.available()) throw new IOException("Bad checkpoint length");
        byte[] value = new byte[n];
        in.readFully(value);
        return value;
    }

    public static PeerSession resume(String peer, byte[] state) throws Exception {
        DataInputStream in = new DataInputStream(new ByteArrayInputStream(state));
        if (in.readInt() != 1) throw new IOException("Unknown checkpoint");
        int id = in.readInt();
        if (id < 1 || id > 16383) throw new IOException("Bad registration");
        byte[] pair = part(in, 4096);
        try {
            PeerSession session = new PeerSession(peer, new IdentityKeyPair(pair), id);
            session.pin(part(in, 33));
            byte[] record = part(in, 524288);
            try {
                if (in.read() != -1) throw new IOException("Trailing session data");
                session.store.storeSession(session.remote, new SessionRecord(record));
                if (!session.established()) throw new IOException("Missing current session");
                session.published = true;
                return session;
            } finally { java.util.Arrays.fill(record, (byte)0); }
        } finally { java.util.Arrays.fill(pair, (byte)0); }
    }

    // Only stored inside the encrypted thread. A setup interrupted by a process
    // restart must keep the precise keys whose public halves were registered.
    public byte[] pendingKeys() throws Exception {
        if (established()) throw new IllegalStateException();
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        DataOutputStream out = new DataOutputStream(buf);
        out.writeByte(1);
        out.writeInt(store.getLocalRegistrationId());
        field(out, store.getIdentityKeyPair().serialize());
        out.writeBoolean(published);
        if (published) {
            field(out, store.loadPreKey(ONE_TIME).serialize());
            field(out, store.loadSignedPreKey(SIGNED).serialize());
            field(out, store.loadKyberPreKey(PQ).serialize());
        }
        return buf.toByteArray();
    }

    public static PeerSession restorePending(String name, byte[] raw) throws Exception {
        DataInputStream in = new DataInputStream(new ByteArrayInputStream(raw));
        if (in.readUnsignedByte() != 1) throw new IOException("Wrong setup version");
        int reg = in.readInt();
        if (reg < 1 || reg > 16383) throw new IOException("Invalid registration");
        PeerSession s = new PeerSession(name, new IdentityKeyPair(field(in,4096)), reg);
        s.published = in.readBoolean();
        if (s.published) {
            s.store.storePreKey(ONE_TIME, new PreKeyRecord(field(in,4096)));
            s.store.storeSignedPreKey(SIGNED, new SignedPreKeyRecord(field(in,4096)));
            s.store.storeKyberPreKey(PQ, new KyberPreKeyRecord(field(in,16384)));
        }
        if (in.available() != 0) throw new IOException("Trailing key data");
        return s;
    }

    public byte[] publicIdentity() { return store.getIdentityKeyPair().getPublicKey().serialize(); }

    // Supplied through an independent trusted pairing channel, never taken from a chat frame.
    public void pin(byte[] publicKey) throws Exception {
        if (pinned != null || MessageDigest.isEqual(publicKey, publicIdentity()))
            throw new SecurityException("Refusing replacement or self pairing");
        IdentityKey key = new IdentityKey(publicKey);
        store.saveIdentity(remote, key);
        pinned = key;
    }

    private void checkIdentity(IdentityKey id) {
        if (pinned == null || !MessageDigest.isEqual(pinned.serialize(), id.serialize()))
            throw new SecurityException("Unverified device identity");
    }

    private static void field(DataOutputStream out, byte[] value) throws IOException {
        out.writeShort(value.length);
        out.write(value);
    }

    private static byte[] field(DataInputStream in, int max) throws IOException {
        int size = in.readUnsignedShort();
        if (size == 0 || size > max) throw new IOException("Invalid public field");
        byte[] value = new byte[size];
        in.readFully(value);
        return value;
    }

    // Fixed key IDs are scoped to a single freshly generated, single-use lab identity.
    public byte[] publishOnce() throws Exception {
        if (published || store.containsSession(remote)) throw new IllegalStateException();
        published = true;
        ECKeyPair one = ECKeyPair.generate(), signed = ECKeyPair.generate();
        KEMKeyPair pq = KEMKeyPair.generate(KEMKeyType.KYBER_1024);
        byte[] ecPublic = signed.getPublicKey().serialize();
        byte[] pqPublic = pq.getPublicKey().serialize();
        byte[] ecSig = store.getIdentityKeyPair().getPrivateKey().calculateSignature(ecPublic);
        byte[] pqSig = store.getIdentityKeyPair().getPrivateKey().calculateSignature(pqPublic);
        long now = System.currentTimeMillis();
        store.storePreKey(ONE_TIME, new PreKeyRecord(ONE_TIME, one));
        store.storeSignedPreKey(SIGNED, new SignedPreKeyRecord(SIGNED, now, signed, ecSig));
        store.storeKyberPreKey(PQ, new KyberPreKeyRecord(PQ, now, pq, pqSig));
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        DataOutputStream out = new DataOutputStream(bytes);
        out.writeByte(FORMAT);
        out.writeInt(store.getLocalRegistrationId());
        field(out, publicIdentity());
        field(out, one.getPublicKey().serialize());
        field(out, ecPublic);
        field(out, ecSig);
        field(out, pqPublic);
        field(out, pqSig);
        return bytes.toByteArray();
    }

    public void initiate(byte[] bundle) throws Exception {
        if (store.containsSession(remote) || published) throw new IllegalStateException();
        DataInputStream in = new DataInputStream(new ByteArrayInputStream(bundle));
        if (in.readUnsignedByte() != FORMAT) throw new IOException("Unknown bundle");
        int registration = in.readInt();
        if (registration <= 0 || registration > 16383) throw new IOException("Bad registration");
        IdentityKey sender = new IdentityKey(field(in, 33));
        checkIdentity(sender);
        PreKeyBundle keys = new PreKeyBundle(registration, DEVICE,
            ONE_TIME, new ECPublicKey(field(in, 33)), SIGNED, new ECPublicKey(field(in, 33)),
            field(in, 64), sender, PQ, new KEMPublicKey(field(in, 2048)), field(in, 64));
        if (in.read() != -1) throw new IOException("Trailing bundle data");
        new SessionBuilder(store, remote).process(keys);
    }

    public byte[] send(byte[] data) throws Exception {
        if (pinned == null || data.length > 16384) throw new IllegalStateException();
        CiphertextMessage message = cipher.encrypt(data);
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        bytes.write(message.getType());
        bytes.write(message.serialize());
        return bytes.toByteArray();
    }

    public byte[] receive(byte[] packet) throws Exception {
        if (pinned == null || packet.length < 2 || packet.length > 65536)
            throw new IOException("Invalid packet");
        byte[] data = java.util.Arrays.copyOfRange(packet, 1, packet.length);
        if (packet[0] == CiphertextMessage.PREKEY_TYPE) {
            PreKeySignalMessage first = new PreKeySignalMessage(data);
            checkIdentity(first.getIdentityKey());
            return cipher.decrypt(first);
        }
        if (packet[0] != CiphertextMessage.WHISPER_TYPE) throw new IOException("Unknown packet type");
        return cipher.decrypt(new SignalMessage(data));
    }

    public boolean established() {
        return store.containsSession(remote) && store.loadSession(remote).getSessionVersion() == 4;
    }

    public boolean hasOneTimeKey() { return store.containsPreKey(ONE_TIME); }
}
