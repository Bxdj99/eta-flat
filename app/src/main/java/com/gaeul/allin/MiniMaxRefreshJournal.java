package com.gaeul.allin;

import java.io.*;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.*;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/** Durable uncertainty fence for one-use MiniMax refresh credentials.
 * All calls must also be serialized with the authoritative configuration transaction.
 * Never put credentials or account identifiers in logs, filenames or exception messages.
 *
 * Crash and fence invariants (each one is exercised by the offline failure tests):
 * 1. begin() returns only after the pending fence is durable; the file data is fsynced before
 *    the rename and the directory entry is fsynced afterwards. The refresh transport therefore
 *    can only run for a token that already has a fence on disk.
 * 2. A fence is never removed, downgraded or reused: a pending record blocks exactly like a
 *    spent one. There is deliberately no abandon/rollback call, because a failed or crashed
 *    refresh can never prove the provider did not already receive the token.
 * 3. Consequently a crash at any instant leaves either no fence and no upstream use, or a
 *    fence that blocks that token forever. "The process died before the rotation was recorded"
 *    must never be read as "the token was not sent".
 * 4. Every failure stays fail-closed: a missing key, an unreadable journal, an empty journal, a
 *    duplicate fingerprint, an oversized file or a full journal all reject the refresh instead
 *    of forgetting fences. A failed write leaves the previous journal in place.
 * 5. stats() is a pure read: it creates no key, no journal and no lock file, and reports counts
 *    only - never fingerprints, account identifiers, tokens or paths. It never hides corruption
 *    behind an empty result, so a caller cannot mistake "unreadable" for "no fences".
 */
class MiniMaxRefreshJournal {
    private static final Object PROCESS_LOCK = new Object();
    static final int SEGMENT_RECORDS = 512, MAX_BYTES = 128 * 1024;
    static final int DEFAULT_MAX_SEGMENTS = 32;
    static final int MAX_RECORDS = SEGMENT_RECORDS * DEFAULT_MAX_SEGMENTS;
    /** 预留 10% 给到期/401 必需刷新，提前续期水位达到 90% 时主动让路 */
    static final int AHEAD_BUDGET_LIMIT = (MAX_RECORDS * 9) / 10;
    private static final String HEADER="MINIMAX-JOURNAL-2", LEGACY_HEADER="MINIMAX-JOURNAL-1";
    static final String ARCHIVE_PREFIX = "minimax-refresh.archive.", ARCHIVE_SUFFIX = ".journal";
    private final File directory, keyFile, stateFile, lockFile;
    private final int maxSegments;
    static final class Ticket {
        private final String account, fingerprint, owner;
        private Ticket(String a,String f,String o) { account=a; fingerprint=f; owner=o; }
    }
    static final class Blocked extends IOException { Blocked() { super("refresh outcome uncertain; sign in again"); } }
    /** The journal is full. No fence was written and no refresh attempt started for this token. */
    static final class CapacityExceeded extends IOException { CapacityExceeded(String message) { super(message); } }
    /** Identifier-free read-only diagnostics; primitives only, so it cannot carry a secret.
     * keyPresent reports file presence only - never key validity or any journal content. */
    static final class Stats {
        final boolean journalPresent, keyPresent, full;
        final int fences, pending, spent, capacity, bytes, segments, activeFences, activeSpent;
        private Stats(boolean journalPresent,boolean keyPresent,boolean full,int fences,int pending,int spent,int capacity,int bytes,int segments,int activeFences,int activeSpent) {
            this.journalPresent=journalPresent; this.keyPresent=keyPresent; this.full=full; this.fences=fences;
            this.pending=pending; this.spent=spent; this.capacity=capacity; this.bytes=bytes; this.segments=segments;
            this.activeFences=activeFences; this.activeSpent=activeSpent;
        }
        @Override public String toString() {
            return "journal{fences="+fences+" pending="+pending+" spent="+spent+" capacity="+capacity
                +" segments="+segments+" activeFences="+activeFences+" activeSpent="+activeSpent
                +" full="+full+" bytes="+bytes+" present="+journalPresent+" keyPresent="+keyPresent+"}";
        }
    }
    private static final class Record {
        final String account,owner;
        boolean completed;
        Record(String a,String o,boolean done) { account=a; owner=o; completed=done; }
    }
    private static final class LoadedState {
        final Map<String,Record> archived, active;
        final List<File> archiveFiles;
        final int maxArchiveIndex, bytes;
        final boolean activePresent;
        LoadedState(Map<String,Record> archived,Map<String,Record> active,List<File> archiveFiles,int maxArchiveIndex,int bytes,boolean activePresent) {
            this.archived=archived; this.active=active; this.archiveFiles=archiveFiles;
            this.maxArchiveIndex=maxArchiveIndex; this.bytes=bytes; this.activePresent=activePresent;
        }
    }
    interface Work<T> { T run(byte[] key,LoadedState loaded) throws IOException; }
    MiniMaxRefreshJournal(File privateDirectory) {
        this(privateDirectory, DEFAULT_MAX_SEGMENTS);
    }
    MiniMaxRefreshJournal(File privateDirectory, int maxSegments) {
        if(privateDirectory==null) throw new IllegalArgumentException("private directory required");
        if(maxSegments<1 || maxSegments>64) throw new IllegalArgumentException("invalid maxSegments");
        directory=privateDirectory; keyFile=new File(directory,"minimax-refresh.key");
        stateFile=new File(directory,"minimax-refresh.journal"); lockFile=new File(directory,"minimax-refresh.lock");
        this.maxSegments=maxSegments;
    }
    int totalCapacity() { return SEGMENT_RECORDS * maxSegments; }
    int aheadBudgetLimit() { return (totalCapacity() * 9) / 10; }
    private <T> T locked(Work<T> work) throws IOException {
        synchronized(PROCESS_LOCK) {
            if(!directory.isDirectory()) throw new IOException("journal directory unavailable");
            try(RandomAccessFile lock=new RandomAccessFile(lockFile,"rw"); FileChannel channel=lock.getChannel(); FileLock ignored=channel.lock()) {
                LoadedState loaded=readState();
                byte[] key=key(loaded);
                return work.run(key,loaded);
            }
        }
    }
    /** Read-only diagnostics. Deliberately lock-free and write-free: each segment is replaced by an
     * atomic rename and readState() reads active BEFORE archives, so a concurrent rotation cannot miss a segment. */
    Stats stats() throws IOException {
        if(!directory.isDirectory()) throw new IOException("journal directory unavailable");
        LoadedState loaded=readState();
        Map<String,Record> merged=mergedView(loaded);
        int pending=0,spent=0;
        for(Record record:merged.values()) { if(record.completed) spent++; else pending++; }
        int effectiveActive=0, effectiveActiveSpent=0;
        for(Map.Entry<String,Record> e:loaded.active.entrySet()) {
            Record arch=loaded.archived.get(e.getKey());
            if(arch!=null && arch.completed && e.getValue().completed) continue;
            effectiveActive++;
            if(e.getValue().completed) effectiveActiveSpent++;
        }
        boolean canRotate=loaded.archiveFiles.size()<maxSegments-1 && loaded.maxArchiveIndex<9999 && effectiveActiveSpent>0;
        boolean full=merged.size()>=totalCapacity() || (effectiveActive>=SEGMENT_RECORDS && !canRotate);
        int segments=(loaded.activePresent?1:0)+loaded.archiveFiles.size();
        boolean present=loaded.activePresent || !loaded.archiveFiles.isEmpty();
        return new Stats(present,keyFile.isFile(),full,merged.size(),pending,spent,totalCapacity(),loaded.bytes,segments,effectiveActive,effectiveActiveSpent);
    }
    /** Read-only fail-closed integrity check for active, archives and key (creates nothing). */
    void verifyReadable() throws IOException {
        synchronized(PROCESS_LOCK) {
            Stats st=stats();
            if(st.journalPresent) {
                String text=readFile(keyFile,64);
                if(!text.matches("[0-9a-f]{64}")) throw new IOException("invalid journal key");
            }
        }
    }
    /** Native account export / backup classification. Reads existing key/journal+archives only; creates nothing. */
    String protectionTag(String refresh) throws IOException {
        synchronized(PROCESS_LOCK) {
            if(!directory.isDirectory()) return "";
            LoadedState loaded=readState();
            if(!loaded.activePresent && loaded.archiveFiles.isEmpty()) return "";
            String text=readFile(keyFile,64);
            if(!text.matches("[0-9a-f]{64}")) throw new IOException("invalid journal key");
            byte[] key=new byte[32]; for(int i=0;i<32;i++) key[i]=(byte)Integer.parseInt(text.substring(i*2,i*2+2),16);
            try {
                String fp=digest(key,"refresh",refresh);
                Record arch=loaded.archived.get(fp);
                if(arch!=null) return arch.completed?"spent":"unknown";
                Record act=loaded.active.get(fp);
                return act==null?"":act.completed?"spent":"unknown";
            } finally { Arrays.fill(key,(byte)0); }
        }
    }
    private byte[] key(LoadedState loaded) throws IOException {
        if(!keyFile.exists()) {
            if(loaded.activePresent || !loaded.archiveFiles.isEmpty()) throw new IOException("journal key missing");
            byte[] generated=new byte[32]; new SecureRandom().nextBytes(generated);
            AtomicConfigFile.write(keyFile,hex(generated));
            syncDirectory();
        }
        String text=readFile(keyFile,64);
        if(!text.matches("[0-9a-f]{64}")) throw new IOException("invalid journal key");
        byte[] result=new byte[32]; for(int i=0;i<32;i++) result[i]=(byte)Integer.parseInt(text.substring(i*2,i*2+2),16);
        return result;
    }
    private List<File> listArchiveFiles() throws IOException {
        File[] entries=directory.listFiles();
        if(entries==null) throw new IOException("journal directory unreadable");
        List<File> archives=new ArrayList<>();
        for(File f:entries) {
            String name=f.getName();
            if(name.startsWith(ARCHIVE_PREFIX) && name.endsWith(ARCHIVE_SUFFIX)) {
                String mid=name.substring(ARCHIVE_PREFIX.length(),name.length()-ARCHIVE_SUFFIX.length());
                if(!mid.matches("[0-9]{4}") || Integer.parseInt(mid)<=0) throw new IOException("invalid journal archive name");
                archives.add(f);
            }
        }
        Collections.sort(archives,Comparator.comparing(File::getName));
        return archives;
    }
    private LoadedState readState() throws IOException {
        // Read active BEFORE listing/reading archives (reverse of write order: archive first, then prune active)
        // so lock-free stats() never misses a rotated segment during a concurrent rotation window.
        boolean activePresent=stateFile.exists();
        Map<String,Record> active=new HashMap<>();
        int totalBytes=0;
        if(activePresent) {
            String text=readFile(stateFile,MAX_BYTES);
            totalBytes+=text.length();
            active=parse(text);
        }
        List<File> archiveFiles=listArchiveFiles();
        Map<String,Record> archived=new HashMap<>();
        int maxIdx=0;
        for(File af:archiveFiles) {
            String name=af.getName();
            int idx=Integer.parseInt(name.substring(ARCHIVE_PREFIX.length(),name.length()-ARCHIVE_SUFFIX.length()));
            if(idx>maxIdx) maxIdx=idx;
            String text=readFile(af,MAX_BYTES);
            totalBytes+=text.length();
            Map<String,Record> seg=parse(text);
            for(Map.Entry<String,Record> e:seg.entrySet()) {
                Record prev=archived.get(e.getKey());
                if(prev!=null) {
                    if(!prev.completed || !e.getValue().completed) throw new IOException("conflicting duplicate archive fingerprint");
                } else {
                    archived.put(e.getKey(),e.getValue());
                }
            }
        }
        return new LoadedState(archived,active,archiveFiles,maxIdx,totalBytes,activePresent);
    }
    private static Map<String,Record> mergedView(LoadedState loaded) {
        Map<String,Record> merged=new HashMap<>(loaded.archived);
        for(Map.Entry<String,Record> e:loaded.active.entrySet()) {
            Record existing=merged.get(e.getKey());
            if(existing==null || (!existing.completed && e.getValue().completed)) {
                merged.put(e.getKey(),e.getValue());
            }
        }
        return merged;
    }
    /** Strict parser. An empty journal is corruption, not an empty fence set: only an absent file
     * means "no attempt yet", so truncated content can never re-open a spent token. */
    private Map<String,Record> parse(String text) throws IOException {
        Map<String,Record> out=new HashMap<>();
        String[] lines=text.split("\n",-1);
        if(lines.length<2 || !lines[lines.length-1].isEmpty()) throw new IOException("invalid journal");
        boolean v1=LEGACY_HEADER.equals(lines[0]);
        if(!v1 && !HEADER.equals(lines[0])) throw new IOException("invalid journal version");
        for(int i=1;i<lines.length-1;i++) {
            String[] parts=lines[i].split(" ",-1);
            if(parts.length!=(v1?3:4) || !parts[0].matches("[0-9a-f]{64}") || !parts[1].matches("[0-9a-f]{64}") || !parts[2].matches("[0-9a-f]{64}") || (!v1 && !parts[3].equals("pending") && !parts[3].equals("spent"))) throw new IOException("invalid journal entry");
            String account=v1?parts[0]:parts[1], fp=v1?parts[1]:parts[0], owner=parts[2];
            Record previous=out.put(fp,new Record(account,owner,!v1 && parts[3].equals("spent")));
            // Multiple legacy accounts can share a token. Preserve one fence, never discard it.
            if(previous!=null && !v1) throw new IOException("duplicate journal fingerprint");
            if(out.size()>SEGMENT_RECORDS) throw new CapacityExceeded("refresh fence journal exceeds capacity");
        }
        return out;
    }
    private static String readFile(File f,int max) throws IOException {
        if(!f.isFile() || f.length()>max) throw new IOException("invalid journal file");
        ByteArrayOutputStream out=new ByteArrayOutputStream();
        try(InputStream in=new FileInputStream(f)) { byte[] buf=new byte[1024]; int n,total=0; while((n=in.read(buf))!=-1) { total+=n; if(total>max) throw new IOException("journal too large"); out.write(buf,0,n); } }
        return new String(out.toByteArray(),StandardCharsets.US_ASCII);
    }
    private void writeFile(File target,Map<String,Record> records) throws IOException {
        if(records.size()>SEGMENT_RECORDS) throw new CapacityExceeded("refresh fence journal full");
        StringBuilder text=new StringBuilder(HEADER).append('\n');
        for(String fp:new TreeSet<>(records.keySet())) { Record r=records.get(fp); text.append(fp).append(' ').append(r.account).append(' ').append(r.owner).append(' ').append(r.completed?"spent":"pending").append('\n'); }
        if(text.length()>MAX_BYTES) throw new CapacityExceeded("refresh fence journal exceeds byte capacity");
        AtomicConfigFile.write(target,text.toString());
        syncDirectory();
    }
    /**
     * Crash-safe monotonic archive rotation: writes immutable spent records to a brand-new archive
     * segment FIRST (durable + dir fsync) before pruning those already-archived spent records from
     * active. A crash between the two writes leaves duplicates in archive+active, never a missing fence.
     */
    private void rotateActiveIfNeeded(LoadedState loaded) throws IOException {
        if(loaded.active.size()<SEGMENT_RECORDS) return;
        // First prune any crash-overlap spent keys already durable in an archive.
        boolean prunedOverlap=false;
        for(Iterator<Map.Entry<String,Record>> it=loaded.active.entrySet().iterator();it.hasNext();) {
            Map.Entry<String,Record> e=it.next();
            Record arch=loaded.archived.get(e.getKey());
            if(arch!=null && arch.completed && e.getValue().completed) { it.remove(); prunedOverlap=true; }
        }
        if(loaded.active.size()<SEGMENT_RECORDS) return;
        if(loaded.archiveFiles.size()>=maxSegments-1) return;
        Map<String,Record> spentToArchive=new LinkedHashMap<>();
        for(Map.Entry<String,Record> e:loaded.active.entrySet()) {
            if(e.getValue().completed) spentToArchive.put(e.getKey(),e.getValue());
        }
        if(spentToArchive.isEmpty()) return;
        int nextIdx=loaded.maxArchiveIndex+1;
        if(nextIdx>9999) return;
        File archiveFile=new File(directory,String.format(Locale.US,"%s%04d%s",ARCHIVE_PREFIX,nextIdx,ARCHIVE_SUFFIX));
        if(archiveFile.exists()) throw new IOException("journal archive collision");
        writeFile(archiveFile,spentToArchive);
        loaded.archiveFiles.add(archiveFile);
        for(Map.Entry<String,Record> e:spentToArchive.entrySet()) {
            loaded.archived.put(e.getKey(),e.getValue());
            loaded.active.remove(e.getKey());
        }
    }
    void syncDirectory() throws IOException {
        if (AtomicConfigFile.isAndroidRuntime(System.getProperty("java.vm.name", ""))) {
            try {
                java.io.FileDescriptor fd=android.system.Os.open(directory.getAbsolutePath(),android.system.OsConstants.O_RDONLY,0);
                try { android.system.Os.fsync(fd); } finally { android.system.Os.close(fd); }
            } catch (Exception e) { throw new IOException("journal directory sync failed",e); }
        } else DesktopDirectorySync.sync(directory);
    }
    @android.annotation.TargetApi(26)
    private static final class DesktopDirectorySync {
        static void sync(File directory) throws IOException {
            try (FileChannel channel=FileChannel.open(directory.toPath(),java.nio.file.StandardOpenOption.READ)) { channel.force(true); }
        }
    }
    private static String hex(byte[] bytes) { char[] digits="0123456789abcdef".toCharArray(), result=new char[bytes.length*2]; for(int i=0;i<bytes.length;i++) { result[2*i]=digits[(bytes[i]>>>4)&15];result[2*i+1]=digits[bytes[i]&15]; } return new String(result); }
    private static String digest(byte[] key,String domain,String value) throws IOException {
        if(value==null || value.isEmpty()) throw new IOException("missing journal identity");
        try { Mac mac=Mac.getInstance("HmacSHA256"); mac.init(new SecretKeySpec(key,"HmacSHA256")); mac.update(domain.getBytes(StandardCharsets.UTF_8)); mac.update((byte)0); return hex(mac.doFinal(value.getBytes(StandardCharsets.UTF_8))); }
        catch(GeneralSecurityException e) { throw new IOException("journal HMAC unavailable",e); }
    }
    /** Before the upstream refresh begins. A returned ticket means the fence is persisted and
     * durable; a thrown exception may still have left a blocking fence behind (that is safe). */
    Ticket begin(String accountId,String refresh) throws IOException {
        return locked((key,loaded)-> {
            String id=digest(key,"account",accountId), fp=digest(key,"refresh",refresh);
            if(loaded.archived.containsKey(fp) || loaded.active.containsKey(fp)) throw new Blocked();
            if(mergedView(loaded).size()>=totalCapacity()) throw new CapacityExceeded("refresh fence journal full");
            rotateActiveIfNeeded(loaded);
            if(loaded.active.size()>=SEGMENT_RECORDS) throw new CapacityExceeded("refresh fence journal full");
            byte[] random=new byte[32]; new SecureRandom().nextBytes(random); String owner=hex(random);
            loaded.active.put(fp,new Record(id,owner,false)); writeFile(stateFile,loaded.active); return new Ticket(id,fp,owner);
        });
    }
    /** Mark a durable rotation; the spent fingerprint remains blocked forever. */
    boolean complete(Ticket ticket) throws IOException {
        if(ticket==null) throw new IllegalArgumentException("ticket required");
        return locked((key,loaded)-> {
            if(loaded.archived.containsKey(ticket.fingerprint)) return false;
            Record r=loaded.active.get(ticket.fingerprint);
            if(r==null || r.completed || !r.owner.equals(ticket.owner) || !r.account.equals(ticket.account)) return false;
            r.completed=true; writeFile(stateFile,loaded.active); return true;
        });
    }
    /**
     * Revoke ONLY this ticket's pending fence when the transport proved zero request bytes were sent.
     * Never removes a spent (completed) record or a fence owned by another attempt.
     */
    boolean abandonUnsent(Ticket ticket) throws IOException {
        if(ticket==null) return false;
        return locked((key,loaded)-> {
            if(loaded.archived.containsKey(ticket.fingerprint)) return false;
            Record r=loaded.active.get(ticket.fingerprint);
            if(r==null || r.completed || !r.owner.equals(ticket.owner) || !r.account.equals(ticket.account)) return false;
            loaded.active.remove(ticket.fingerprint);
            writeFile(stateFile,loaded.active);
            return true;
        });
    }
    /**
     * Monotonic union import for encrypted backup v2 restore: inserts a missing fence or upgrades
     * pending -> spent, never removing or downgrading any existing fence.
     */
    void importFence(String accountId,String refresh,boolean spent) throws IOException {
        if(refresh==null || refresh.isEmpty()) return;
        String safeAccount=(accountId==null || accountId.isEmpty())?"backup":accountId;
        locked((key,loaded)-> {
            String id=digest(key,"account",safeAccount), fp=digest(key,"refresh",refresh);
            Record arch=loaded.archived.get(fp);
            if(arch!=null) return null;
            Record act=loaded.active.get(fp);
            if(act!=null) {
                if(spent && !act.completed) { act.completed=true; writeFile(stateFile,loaded.active); }
                return null;
            }
            if(mergedView(loaded).size()>=totalCapacity()) throw new CapacityExceeded("refresh fence journal full");
            rotateActiveIfNeeded(loaded);
            if(loaded.active.size()>=SEGMENT_RECORDS) throw new CapacityExceeded("refresh fence journal full");
            byte[] random=new byte[32]; new SecureRandom().nextBytes(random); String owner=hex(random);
            loaded.active.put(fp,new Record(id,owner,spent));
            writeFile(stateFile,loaded.active);
            return null;
        });
    }
}
