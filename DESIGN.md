# Gecko Distributed Design

| | |
|---|---|
| **Status** | Draft for review. Nothing in this document is implemented yet unless it says so. |
| **Date** | 2026-12-30 |
| **Code baseline** | Commit `f924d23` plus two changes made on top of it (compaction moved onto the flush thread, and `wal.sync.interval.ms=0` for fsync per write) |
| **Agreed so far** | AP rather than CP |
| **Proposed** | Everything else. The [decision log](#4-decision-log) lists each choice and its status. |

## Contents

1. [Summary](#1-summary)
2. [Goals, non-goals and guarantees](#2-goals-non-goals-and-guarantees)
3. [Where Gecko is today](#3-where-gecko-is-today)
4. [Decision log](#4-decision-log)
5. [Architecture](#5-architecture)
6. [Versions and conflict resolution](#6-versions-and-conflict-resolution)
7. [Storage engine changes](#7-storage-engine-changes)
8. [Durability and group commit](#8-durability-and-group-commit)
9. [Partitioning and placement](#9-partitioning-and-placement)
10. [Coordinator, quorums and read repair](#10-coordinator-quorums-and-read-repair)
11. [Failure detection](#11-failure-detection)
12. [Hinted handoff](#12-hinted-handoff)
13. [Anti-entropy repair](#13-anti-entropy-repair)
14. [Deletes and tombstone GC](#14-deletes-and-tombstone-gc)
15. [Node lifecycle and dynamic membership](#15-node-lifecycle-and-dynamic-membership)
16. [APIs](#16-apis)
17. [Configuration](#17-configuration)
18. [Failure scenarios](#18-failure-scenarios)
19. [Security](#19-security)
20. [Observability](#20-observability)
21. [Testing](#21-testing)
22. [Migration](#22-migration)
23. [Build plan](#23-build-plan)
24. [Alternatives considered](#24-alternatives-considered)
25. [Deferred work](#25-deferred-work)
26. [Open questions](#26-open-questions)
27. [Glossary](#27-glossary)

---

## 1. Summary

Gecko becomes a leaderless, replicated key-value store in the style of Dynamo and Cassandra. Every node runs the same code. Each key belongs to one of 256 fixed partitions, and each partition is stored on three nodes. Any node can take a client request and coordinate it.

- **Writes** go to all three replicas and succeed once two have them safely on disk.
- **Reads** ask the replicas, wait for two answers, and return the newest version.
- **Conflicts** are settled by last write wins (LWW), using a hybrid logical clock (HLC) instead of the raw system clock.
- **Failures** are repaired in three layers: read repair, hinted handoff, and background anti-entropy.

The existing LSM engine stays, with one fundamental change. Today it decides which value is newest by *position* (memtable before SSTable, newer table before older table). In a leaderless system, old values can arrive late, so position no longer means anything. The engine must compare *versions* everywhere. That change comes first, because every later stage depends on it.

Four areas can lose data if they are wrong, so they get the most care here: versioning, fsync, deletes and membership changes. Mistakes elsewhere mostly cost speed or availability.

---

## 2. Goals, non-goals and guarantees

### 2.1 Goals

- Keep serving reads and writes at the default level with any one node down.
- Never lose a write acknowledged at `QUORUM` because of one node failure, including a power loss.
- Let each request choose its balance between consistency and availability.
- Repair replicas automatically after an outage.
- Keep every node identical, with no special leader or metadata server.
- Be buildable in stages, each of which works on its own.

### 2.2 Non-goals

- **Linearizability.** See [2.4](#24-what-is-not-guaranteed).
- **Compare-and-set, locks and counters.** They need consensus or special data types.
- **Multi-key transactions.** `/bulk` stays a set of independent writes.
- **Ordered range scans across the cluster.** Hashing scatters neighbouring keys.
- **Multiple data centres.** The design assumes one low-latency network.
- **Keeping both sides of a concurrent write.** LWW keeps one.

### 2.3 What is guaranteed

These assume `N=3`, group commit, and clocks within the allowed drift.

| Guarantee | Condition |
|---|---|
| An acknowledged write survives the permanent loss of any one replica | Written at `QUORUM` |
| A read sees every write acknowledged before the read began, or a version that beat it | Write and read both at `QUORUM` |
| Reads do not go back in time | Both reads at `QUORUM`, because read repair is blocking |
| A client reads its own writes | Write and read both at `QUORUM` |
| A write is ordered after the value the client read | The client sends back the version token from the read |
| Replicas converge | Writes stop, nodes can reach each other, and repair completes |
| A deleted key does not come back | Tombstone GC follows the rules in [section 14](#14-deletes-and-tombstone-gc) |

### 2.4 What is not guaranteed

- **`W + R > N` is not linearizability.** Two writes can be ordered differently from real time if clocks differ.
- **One of two concurrent writes is lost**, even though both clients got a success response.
- **A later write can lose to an earlier one** if it goes through a node whose clock is behind and the client does not send a version token. See [6.5](#65-when-a-later-write-can-still-lose).
- **A failed write may still take effect.** A timeout means "unknown", not "no". See [10.4](#104-what-a-failed-write-means).
- **`ONE` gives no freshness guarantee.**

### 2.5 What AP means here

This design uses *strict* quorums, so it is not "always writable" at every level. During a network partition:

| Reachable replicas of the key | `ONE` | `QUORUM` | `ALL` |
|---|---|---|---|
| 3 | works | works | works |
| 2 | works | works | fails |
| 1 | works | fails | fails |
| 0 | fails | fails | fails |

A client that values availability over freshness uses `ONE`, and replicas reconcile later. The Dynamo paper goes further with *sloppy* quorums, where any healthy node can accept a write. We don't, because a sloppy quorum breaks the overlap that makes `QUORUM` reads fresh. See [section 12](#12-hinted-handoff).

In PACELC terms, Gecko is PA/EL at `ONE`. At `QUORUM` it gives up some latency and availability for fresher reads.

---

## 3. Where Gecko is today

### 3.1 What we keep

| Piece | State |
|---|---|
| WAL with CRC32 per record | Done |
| `ConcurrentSkipListMap` memtable, frozen and flushed in the background | Done |
| Immutable SSTables with a bloom filter and sparse index | Done |
| Crash-safe ordering: fsync SSTable, fsync manifest, then delete the WAL segment | Done |
| Refusing to start when a listed SSTable is missing | Done |
| Corruption reported as an error, never as a miss | Done |
| k-way merge compaction behind a `CompactionStrategy` interface | Done |
| Tombstone deletes | Done |
| Prometheus metrics, a write benchmark and a `kill -9` crash test | Done |

### 3.2 Problems that affect this design

These come from reading the code. #3 shows up in the benchmark results. #9 and #12 were reproduced: after a torn line, the next table added was missing after a restart, and with small memtables two segments often shared a file, which lost writes across a restart. The problems marked stage 0 are now fixed, each with a test. The rest have not been reproduced yet.

| # | Problem | Where | Why it matters | Fixed in |
|---|---|---|---|---|
| 1 | The newest value is chosen by position, not version | `DiskStoreServiceImpl.get`, `CompactionEngine.kWayMerge`, `Memtable.put` | A late repair would overwrite newer data | Stage 1 |
| 2 | Two writes to one key can reach the WAL and memtable in different orders | `DiskStoreServiceImpl.put` | The value can change after a restart (listed in the README) | Stage 1 |
| 3 | Flushes wait behind compaction, and nothing limits waiting memtables | `flushExecutor` | Both benchmark runs with this setup and compaction on reported a growing backlog. Sustained overload can exhaust the heap. | Stage 1 |
| 4 | A frozen WAL segment is never fsynced | The background sync only covers `activeWal` | After a rotation, the last writes in the old segment stay at risk until the flush finishes. That can be longer than the documented 200 ms, especially behind a compaction. `wal.sync.interval.ms=0` is not affected. | Stage 0 |
| 5 | A failed flush is never retried, and its memtable stays in the read path | `flushImmutable` catch block | The old memtable is checked before SSTables, so it can hide newer data flushed after it | Stage 1 |
| 6 | Compaction can close an SSTable during a read | `CompactionEngine.maybeCompact`, `SSTable.deleteFiles` | The read fails (listed in the README) | Stage 1 |
| 7 | `get` throws the same exception for "deleted" and "never existed" | `Memtable.get`, `DiskStoreServiceImpl.get` | A coordinator must know about the delete, or it will return an old value from another replica | Stage 1 |
| 8 | A slow read can put an old value in the cache after a flush has cleared that key | `readCache.put` in `get` | A stale value is served until the next write to the key | Stage 1 |
| 9 | A torn manifest line merges with the next append | `Manifest.appendToDisk` | The combined line is skipped as malformed, so a committed SSTable is forgotten after its WAL is deleted | Stage 0 |
| 10 | Compaction writes one `ADD` and several `REMOVE` lines separately | `CompactionEngine.maybeCompact` | Safe today. Once tombstones are dropped, a crash partway through can bring deleted data back. | Stage 1 |
| 11 | WAL fsync errors in the background thread are only printed | `WriteAheadLog.sync` | Writes keep being acknowledged after the disk has failed | Stage 0 |
| 12 | WAL segments are named by millisecond | `WriteAheadLog.createSegment` | Two segments in one millisecond share a file, and the flush would delete live data | Stage 0 |
| 13 | WAL replay skips a bad record and continues | `WriteAheadLog.readAllEntries` | If the length itself is corrupt, everything after it is misread | Stage 0 |
| 14 | Compaction builds its whole output in memory, and offsets are `int` | `kWayMerge`, `writeEntriesToSST` | Heap use grows with the database, and a table can't pass 2 GB | Stage 1 |
| 15 | Keys and values are `String` using the platform charset | `MemTableRecord` | Nodes with different defaults would disagree on bytes and hashes | Stage 1 |
| 16 | The engine is a Spring singleton, and the SSTable counter is static | `DiskStoreServiceImpl`, `SSTable` | Tests can't cleanly run several nodes in one JVM | Stage 1 |
| 17 | A WAL segment that could not be deleted after its flush is only logged | `flushImmutable`, `recoverFromWAL` | It is replayed on the next start, and its old values can hide newer SSTables | Stage 1 |

Smaller cleanups, all in stage 0:

- `getTimestamp()` multiplies milliseconds by 1000.
- `logging.level.com.bhav.gecko=DEBUG` logs every bloom filter add and lookup.
- `checkAndInitiateFlush` logs `memtable.toString()`, which prints user values.
- The property name `memtable.flsuh.threshold` is misspelled. Support the old name when renaming it.
- `BloomFilterStore` is marked `@Component` but is never used as a bean.
- The `Header` comment says 17 bytes, but the header is 21. The sparse index comment says every 1000th key, but it is every 4th.
- `minKey` and `maxKey` are not restored by `SSTable.loadFromDisk`.

### 3.3 Benchmark numbers worth knowing

From `target/bench-results`, December 22. Laptop with a Ryzen 5 4600H, ext4, 8 threads, 100-byte values, 15-second runs.

| Configuration | Writes per second | Notes |
|---|---|---|
| fsync every 200 ms, compaction off | 59,400 to 95,914 across four runs | Large variation between runs |
| fsync every write, compaction off | 900 | p50 about 1.0 ms, p99 about 197 ms |
| fsync every 200 ms, compaction on, shared thread | 46,609 and 111,444 sustained | Backlog grew in both runs |

Fsync per write is about 66 to 107 times slower than periodic fsync here. That gap is the reason for group commit ([section 8](#8-durability-and-group-commit)).

---

## 4. Decision log

| # | Decision | Choice | Difficulty | If it is wrong | Status |
|---|---|---|---|---|---|
| D1 | Consistency model | AP, leaderless | Medium | Defines what we can promise | **Agreed** |
| D2 | Conflict resolution | LWW with HLC versions | Medium | **Lost writes** | Proposed |
| D3 | Partitioning | 256 fixed partitions, hashed | Low | Uneven load | Proposed |
| D4 | Placement | Explicit table in the cluster config | Low | Wrong owner, caught by the epoch check | Proposed |
| D5 | Coordinator | Any node, smart client later | Low | One extra hop | Proposed |
| D6 | Quorum | `N=3`, `W=2`, `R=2`, strict, per request | Low | Stale reads | Proposed |
| D7 | Read repair | Blocking for the quorum, background for the rest | Low | Reads go back in time | Proposed |
| D8 | Durability | Group commit before acknowledging | Medium | **Acknowledged writes lost** | Proposed |
| D9 | Failure detection | Gossip with a fixed timeout | Medium | Slow or failed requests | Proposed |
| D10 | Hinted handoff | Append-only files, never counted toward `W` | Medium | Weaker quorums | Proposed |
| D11 | Anti-entropy | 1024 flat bucket hashes per partition | Medium | Replicas stay different | Proposed |
| D12 | Tombstone GC | Grace period and a confirmed repair | Medium | **Deleted data returns** | Proposed |
| D13 | Membership | Static first, then four phases | High | **Data loss during moves** | Proposed |
| D14 | Transport | gRPC between nodes, HTTP for clients | Low | Rework | Proposed |

---

## 5. Architecture

```mermaid
flowchart TB
    C["Client"] -->|HTTP| N1
    subgraph N1["Node 1 (every node is identical)"]
        API["Client API"] --> CO["Coordinator"]
        CO --> RS["Replica service"]
        RS --> EN["Storage engine"]
        CO --> HI["Hint store"]
        GO["Gossip"] --> CO
        RE["Repair"] --> RS
    end
    CO -->|gRPC| N2["Node 2"]
    CO -->|gRPC| N3["Node 3"]
    GO <-->|gRPC| N2
    RE <-->|gRPC| N3
```

| Component | Responsibility | Must not do |
|---|---|---|
| **Client API** | Parse HTTP, map results to status codes | Know about replicas |
| **Coordinator** | Create versions, send to replicas, count acknowledgements, merge reads, repair | Touch storage files |
| **Replica service** | Check ownership and epoch, apply or read one local record | Create versions |
| **Storage engine** | Store versioned records durably | Know about the cluster |
| **Cluster config** | Say which nodes own each partition | Change because a node looks down |
| **Gossip** | Say which nodes look alive | Change ownership |
| **Hint store** | Keep writes for replicas that missed them | Count toward a quorum |
| **Repair** | Find and fix differences between replicas | Skip version checks |

**Ownership and liveness are separate.** "Who owns this key" comes only from the cluster config. "Who looks alive" comes only from gossip. A wrong guess about liveness can then slow a request down, but it can never move data or make two nodes disagree about owners.

### Proposed packages

```
com.bhav.gecko
├── api/          HTTP controllers
├── cluster/      ClusterConfig, PartitionTable, NodeId
├── clock/        HybridClock, Version, ClockReservation
├── coordinator/  Coordinator, ConsistencyLevel, ReadRepair
├── replica/      ReplicaService, gRPC server and client
├── gossip/       Gossiper, FailureDetector
├── hints/        HintStore, HintReplayer
├── repair/       BucketHasher, RepairSession, RepairLog
└── store/        The existing engine, exposed as StorageEngine
```

---

## 6. Versions and conflict resolution

### 6.1 What a version is

A version is a pair: `(hlc, nodeId)`.

- `hlc` is 64 bits: 48 bits of milliseconds, then a 16-bit counter.
- `nodeId` is the 16-bit id of the coordinator that created the version. It breaks ties.

Versions are compared by `hlc` first, then `nodeId`. This is a total order, so every replica picks the same winner without talking to the others.

Two rules make versions unique:

1. A node never issues the same `hlc` twice, including across restarts ([6.4](#64-restarts-and-clocks-that-go-backwards)).
2. Node ids are never reused. A replacement machine gets a new id. Id `0` is reserved for migrated data.

### 6.2 The clock

```java
public final class HybridClock {
    private static final long MAX_DRIFT_MS = 500;

    private final ClockReservation reservation;
    private long last; // 48 bits of milliseconds | 16-bit counter

    /** Creates the version for a new client write. */
    public synchronized long next() {
        last = Math.max(System.currentTimeMillis() << 16, last + 1);
        reservation.ensureCovers(last >>> 16); // see 6.4
        return last;
    }

    /** Records a version seen from a client or another node. */
    public synchronized void observe(long remote) {
        if ((remote >>> 16) > System.currentTimeMillis() + MAX_DRIFT_MS) {
            throw new ClockDriftException(remote);
        }
        last = Math.max(last, remote);
    }
}
```

If more than 65,536 versions are created in one millisecond, the counter carries into the milliseconds. The clock runs slightly ahead, and order is preserved.

### 6.3 Where the clock is used

| Event | Action |
|---|---|
| Client write | `observe` the client's token if there is one, then `next()` |
| Replica receives a write | `observe` its version. Reject it if it is too far ahead. |
| Coordinator receives read replies | `observe` the newest version |

**Drift.** All nodes must run NTP. A coordinator whose clock is over 500 ms ahead has its writes rejected by healthy replicas, so a bad clock stops one node instead of corrupting data. A replica whose clock is far *behind* rejects everyone else's writes. The other two replicas still form a quorum, and an alert on rejected versions finds the bad node.

### 6.4 Restarts and clocks that go backwards

It is not enough to restart the clock from the highest version in the local WAL and SSTables. Any node can coordinate, so a node may have issued versions for keys it does not store. If its system clock then steps back during a restart, it could issue the same version twice for different values.

So the node saves an upper bound for its clock:

1. `clock.state` holds a bound in milliseconds. Updates are fsynced.
2. The clock never issues a version at or beyond the bound.
3. A background task moves the bound to `now + 3 s` when less than 1 second is left. If the bound is reached, `next()` waits for that update.
4. On startup, the node waits until the system clock passes the saved bound. That is normally a few seconds at most.
5. If the system clock is more than 10 seconds behind the bound, the node refuses to start and reports a clock problem.

Waiting is better than starting the clock *at* the bound. That would put it seconds ahead, and other nodes would reject its writes for drift.

### 6.5 When a later write can still lose

1. A client writes `x=1` through node A, whose clock is 300 ms ahead. It succeeds.
2. The client writes `x=2` through node B, whose clock is accurate.
3. The second write gets a lower version, so `x=1` stays, although both writes succeeded.

Three things limit this:

- **Version tokens.** Every read and write response includes a version token. If the client sends it with its next write, B's clock moves past it and `x=2` wins. The client library should do this automatically.
- **A `superseded` flag.** When a replica already holds a newer version, it says so in its reply. At `QUORUM`, the second write's replicas always overlap the first write's, so this case is always detected. The response sets `"superseded": true`.
- **NTP**, which keeps the window small.

The coordinator does **not** retry a superseded write with a newer version. Another client may already have read the first attempt and written something based on it. A retry would silently overwrite that newer write. The client has to decide.

### 6.6 The rule for applying a record

Every write on every replica goes through one function, whether it came from a client, read repair, a hint, anti-entropy or streaming:

> Store the record if there is no record for the key, or if its version is higher. Otherwise ignore it.

This makes applying a record:

- **Commutative:** any arrival order gives the same result.
- **Idempotent:** applying it twice changes nothing.

Those two properties are why retries, duplicates and overlapping repairs are all safe. Repairs must keep the original version. Creating a new version during a repair would make an old value look new.

---

## 7. Storage engine changes

### 7.1 Record format v2

Little-endian, 24-byte header:

| Offset | Size | Field | Notes |
|---|---|---|---|
| 0 | 4 | `checksum` | CRC32 of every byte after this field |
| 4 | 1 | `format` | `2` |
| 5 | 1 | `flags` | Bit 0 is the tombstone. Other bits must be zero. |
| 6 | 8 | `hlc` | Replaces `timeStamp` |
| 14 | 2 | `nodeId` | Unsigned |
| 16 | 4 | `keySize` | Includes the partition prefix |
| 20 | 4 | `valueSize` | `0` for a tombstone |
| 24 | | key bytes, then value bytes | |

Check `keySize` and `valueSize` against the configured limits *before* allocating memory, because a corrupt length could otherwise ask for gigabytes.

### 7.2 Keys

- Keys and values become `byte[]`. HTTP text is converted as UTF-8 explicitly.
- The stored key is a 2-byte big-endian partition id followed by the user's key. Each partition is then contiguous in every memtable and SSTable, so repair and streaming become ordinary range scans.
- Keys sort by unsigned byte order. This differs from `String.compareTo` for some characters, so old SSTables can't be reused directly ([section 22](#22-migration)).
- The prefix goes in during stage 1, even though partitions are first used in stage 3. This avoids changing the disk format twice.

### 7.3 Memtable

```java
/** Returns true if the record was stored. */
public boolean putIfNewer(Key key, Record rec) {
    while (true) {
        Record old = data.putIfAbsent(key, rec);
        if (old == null) {
            sizeInBytes.addAndGet(rec.size());
            return true;
        }
        if (rec.version().compareTo(old.version()) <= 0) {
            return false;
        }
        if (data.replace(key, old, rec)) {
            sizeInBytes.addAndGet(rec.size() - old.size());
            return true;
        }
    }
}
```

`replace(key, old, new)` compares with `equals`, so `Record` must keep identity equality. The loop retries if another thread changed the entry, and the size stays exact.

This also fixes problem 2. The WAL and memtable may see two writes in different orders, but both orders give the same winner.

### 7.4 Local reads

A memtable hit is no longer the final answer. A late repair can put an *older* value in the memtable while a newer one sits in an SSTable.

```java
ReadResult read(Key key) {
    try (EngineView view = acquireView()) {
        Record best = newest(view.active().get(key), view.frozen(), key);

        // Tables are sorted by maxVersion, highest first.
        for (SSTable table : view.tables()) {
            if (best != null && best.version().compareTo(table.maxVersion()) >= 0) {
                break; // no remaining table can hold anything newer
            }
            if (table.mightContain(key)) {
                best = newer(best, table.search(key));
            }
        }
        return ReadResult.of(best); // VALUE, TOMBSTONE or ABSENT
    }
}
```

- The result says `VALUE`, `TOMBSTONE` or `ABSENT`. Only the client API turns a tombstone into "not found".
- The `maxVersion` check keeps normal reads fast. For a recently written key, the memtable's version beats every table and no disk read is needed.
- A corrupt record is still an error, never a miss. The coordinator treats that replica as having not answered.

### 7.5 Engine view and reference counting

Readers need a consistent set of memtables and tables that stay open while they are used. One immutable `EngineView` holds the active memtable, the frozen memtables and the SSTables. Flush and compaction publish a new view with a single reference swap.

- A reader increments the view's reference count and decrements it when done. Taking a reference fails if the count has already reached zero, and the reader then loads the current view again.
- Each view holds a reference to each of its SSTables.
- Compaction marks replaced tables as obsolete. A table's files are closed and deleted only when its last reference is released.
- Repair and streaming hold a view for a long time. This keeps old files on disk, so track the oldest open view as a metric.

This fixes problem 6 and replaces the current two-step swap.

### 7.6 SSTable changes

- **New `.meta` file:** format version, min and max key, record count, tombstone count, min and max version, data file length, and a checksum. It is fsynced with the other files.
- **`long` offsets** in the index and in memory.
- **Lock-free reads** using `FileChannel.read(buffer, position)`. One Java hazard: interrupting a thread during such a read closes the channel for *every* reader. Never interrupt reader threads.
- **Index entries every 4 KB of data** instead of every 4th key.
- **Range iterator** from a start key to an end key, used by repair and streaming.
- **Per-engine SSTable counter** instead of a static one.

### 7.7 Compaction

- Merge order becomes key ascending, then version descending. The first record for each key wins.
- Output is streamed to disk one record at a time. Size the bloom filter from the sum of the input record counts.
- Handle an empty result. Once tombstones can be dropped, a merge may produce no records, and `writeEntriesToSST` currently fails on an empty list.
- Compaction moves back to its own thread. The ordering problem that forced it onto the flush thread disappears when versions decide the winner, and flushes stop waiting behind it.
- Keep `MergeAllStrategy` first. Add a size-tiered strategy once data outgrows it, because merge-all rewrites everything each time.

### 7.8 Manifest

- **One atomic line per compaction:** `REPLACE:<new>:<old>,<old>,...:<crc>`. It either applies fully or not at all.

  Without it, once tombstones are dropped: compaction writes `ADD` for a merged table that no longer contains a tombstone, then removes the table holding that tombstone, then crashes before removing the older table with the original value. On restart, the deleted value is back.
- **A checksum on every line.**
- **Repair the tail on load.** Truncate a damaged last line before appending again. A damaged line anywhere else is corruption, and the engine refuses to start.
- Startup deletes SSTable files the manifest does not list.

### 7.9 Read cache

The cache holds "the newest version among the SSTables" for a key. It never replaces the memtable check, and the two results are compared by version.

To stop a slow read from caching an old value (problem 8), each cache insert carries the id of the view it was read from. The cache drops the insert if a flush or compaction has published a newer view since. The check and the insert happen under the cache's lock.

### 7.10 Backpressure

- Allow at most 4 frozen memtables. Beyond that, writes wait.
- A write that waits longer than its deadline fails with `OVERLOADED`, before anything is written to the WAL.
- Retry a failed flush with increasing delays. If it keeps failing, the limit above stops new writes instead of filling the heap.

### 7.11 Engine interface

`DiskStoreServiceImpl` becomes a plain class with a constructor, so a test can run three nodes in one JVM.

```java
public interface StorageEngine extends AutoCloseable {
    /** Returns once the record is durable. Keeps the version it is given. */
    ApplyResult apply(Record record);            // APPLIED, or SUPERSEDED with the newer version
    ReadResult read(Key key);                    // VALUE, TOMBSTONE or ABSENT
    RecordIterator scanPartition(int partition); // newest version per key, tombstones included
}
```

Detecting `SUPERSEDED` rarely needs a disk read. If the new version is higher than every SSTable's `maxVersion`, checking the memtables is enough. Repairs and hints skip the check because they don't use the answer.

---

## 8. Durability and group commit

### 8.1 Why periodic fsync is not enough

A common argument is that replication covers the fsync gap. With quorums, it does not fully:

1. A write reaches A and B, and both acknowledge it. `W=2` is met.
2. A loses power before its next fsync and restarts without the write.
3. A `QUORUM` read asks A and C. Neither has the write.

`W + R > N` was satisfied, but the read is stale. The overlap rule assumes that a replica never forgets what it acknowledged.

### 8.2 Group commit

Many writers share one fsync. Each writer waits only until its own bytes are durable.

```java
final class WalSegment {
    long append(byte[] entry);      // under a short lock, returns the end position
    void awaitDurable(long position);

    // One sync thread per active segment:
    void syncLoop() {
        while (running) {
            long target = waitForNewBytes();
            channel.force(false);
            durablePosition = target;
            wakeWaiters();
        }
    }
}
```

While one fsync runs, new writes collect and share the next one. More concurrent writers therefore means bigger batches, not more fsyncs.

### 8.3 Write order on a replica

1. Take the shared rotation lock.
2. Append to the WAL and wait until it is durable.
3. Insert into the memtable with `putIfNewer`.
4. Update the read cache.
5. Release the lock and acknowledge.

The memtable insert comes *after* the fsync. Otherwise a reader could see a value that a power loss then erases.

### 8.4 Avoiding a deadlock

**The sync thread must never take `rwLock`.** Today's background sync does. With group commit, that would deadlock:

- Writers hold the read lock while waiting for the sync thread.
- A rotation is queued for the write lock.
- The sync thread asks for the read lock and queues behind the rotation.

Each segment owns its sync thread, so no shared lock is needed.

### 8.5 Rotation and errors

- Rotation happens only when no writer holds the shared lock, so everything in a frozen segment is already durable. This also fixes problem 4.
- **A failed fsync is fatal for the node.** The kernel may already have dropped the unsaved pages, so a retry can report success for data that is gone. Fail every waiting writer, stop accepting writes, report the node as down, and require a restart.
- Replay of a segment stops at its first bad record. In `group` mode a torn tail in the newest segment is normal after a crash. A bad record in any older segment is corruption, and the node must enter `REBUILDING` ([15.2](#152-node-states)).

### 8.6 Modes

| `wal.sync.mode` | Behaviour | Use |
|---|---|---|
| `group` | fsync before acknowledging, shared by many writers | Default for a cluster |
| `periodic` | fsync every `wal.sync.interval.ms` | Data you can afford to lose. Voids the guarantees in [2.3](#23-what-is-guaranteed). |

Group commit replaces today's `wal.sync.interval.ms=0` mode. It gives the same guarantee without a separate fsync per write.

---

## 9. Partitioning and placement

### 9.1 Mapping a key to a partition

```java
long h = Hashing.murmur3_128(0).hashBytes(userKey).asLong();
int partition = (int) (h >>> 56);         // top 8 bits: 0 to 255
int bucket    = (int) (h >>> 46) & 0x3FF; // next 10 bits, used by repair
```

Guava is already a dependency. Add a test with fixed inputs and expected outputs, because a change to this function would make existing data unreachable.

### 9.2 Why fixed partitions

A classic consistent hashing ring with virtual nodes places each node at many random points. Fixed partitions keep the main benefit, which is moving only a small share of the data when nodes change, and are simpler:

| | Random virtual nodes | Fixed partitions |
|---|---|---|
| Unit of repair and streaming | Irregular ranges that change with membership | The same 256 units forever |
| Data layout on disk | Scattered | Contiguous, using the key prefix |
| Balance | Statistical | Assigned directly |
| Main limit | More bookkeeping | The partition count can't easily change |

This is close to the fixed-partition strategy described in the Dynamo paper. With `N=3`, 256 partitions give 768 replicas, or about 10 per node on 75 nodes. That is far beyond what this project needs.

### 9.3 Placement table

Owners are listed explicitly in a cluster config file that is identical on every node:

```yaml
clusterId: gecko-dev
epoch: 1
partitionCount: 256
replicationFactor: 3
nodes:
  - { id: 1, address: "10.0.0.1:9090", zone: a }
  - { id: 2, address: "10.0.0.2:9090", zone: b }
  - { id: 3, address: "10.0.0.3:9090", zone: c }
partitions:
  0: [1, 2, 3]
  1: [2, 3, 1]
  # ... generated for all 256
```

A small command-line tool generates the table. Its rules:

- The three replicas are always different nodes.
- They are in different zones when enough zones exist.
- Replica counts differ by at most one between nodes, when zones allow it.
- A new table moves as few replicas as possible from the previous one.

Port 9090 is the default for Prometheus in `docker-compose.yml`, so pick a different gRPC port when running both on one machine.

### 9.4 Epoch checks

- Every internal request carries the config `epoch` and `clusterId`.
- A replica rejects a request with the wrong epoch, or for a partition it does not own.
- At startup, nodes compare a hash of the config and refuse to join if the same epoch has different content.

A misconfigured node then fails loudly instead of storing data in the wrong place.

---

## 10. Coordinator, quorums and read repair

### 10.1 Consistency levels

| Level | Acknowledgements for `N=3` | Use |
|---|---|---|
| `ONE` | 1 | Best availability, may be stale |
| `QUORUM` | 2 | Default |
| `ALL` | 3 | Fails if any replica is down |

Writes at `ALL` with reads at `ONE` also overlap (`3 + 1 > 3`), as do writes at `ONE` with reads at `ALL`. Each fails on one side when a single replica is down.

### 10.2 Write path

```mermaid
sequenceDiagram
    autonumber
    participant C as Client
    participant N as Coordinator
    participant A as Replica A
    participant B as Replica B
    participant D as Replica C (down)
    C->>N: put(key, value, token)
    N->>N: find replicas, observe token, create version
    par send to all live replicas
        N->>A: apply(record)
        N->>B: apply(record)
    end
    A->>A: WAL, fsync, memtable
    B->>B: WAL, fsync, memtable
    A-->>N: applied
    B-->>N: applied
    Note over N: 2 acknowledgements, quorum met
    N-->>C: success and version token
    N->>N: store a hint for C
```

1. Validate the key and value sizes.
2. Look up the partition's replicas.
3. If fewer than `W` replicas look alive, fail with `UNAVAILABLE` *before* sending anything.
4. Create the version.
5. Send the record to every live replica in parallel. Call the local engine directly if this node is a replica.
6. Return success after `W` acknowledgements. Keep collecting the others in the background.
7. For each replica that was down, failed or timed out, store a hint, but only if the write reached `W`.
8. If the deadline passes first, return `TIMEOUT`.

A delete is the same operation with a tombstone record.

### 10.3 Read path

```mermaid
sequenceDiagram
    autonumber
    participant C as Client
    participant N as Coordinator
    participant A as Replica A
    participant B as Replica B
    C->>N: get(key)
    par ask all live replicas
        N->>A: read(key)
        N->>B: read(key)
    end
    A-->>N: value, version 20
    B-->>N: value, version 10
    Note over N: version 20 wins, B is stale
    N->>B: apply(version 20)
    B-->>N: applied
    N-->>C: value and version token
```

1. Ask every live replica and wait for the first `R` answers. Asking all three costs more work, but one slow replica doesn't delay the read.
2. Pick the highest version. `TOMBSTONE` counts as an answer with a version. `ABSENT` is an answer without one.
3. If any of those `R` replicas is behind, send it the winning record and **wait** until `R` replicas have it.
4. Return the value, or "not found" for a tombstone or `ABSENT`.
5. Repair any replica that answers later in the background.

**Why step 3 must wait.** Suppose a write reached only replica A. A read from A and B returns the new value. If the coordinator replies without repairing B, the next read from B and C returns the old value. The client has gone back in time.

If the blocking repair can't finish before the deadline, the read fails with `TIMEOUT` instead of returning a value that might later disappear. At `ONE`, nothing blocks and all repair is in the background.

### 10.4 What a failed write means

| Result | Meaning | Client action |
|---|---|---|
| Success | At least `W` replicas have it on disk | None |
| `UNAVAILABLE` | Nothing was sent | Safe to retry |
| `TIMEOUT` | Unknown. Some replicas may have it, and it may appear later. | Read before retrying if order matters |

There is no rollback. A retry creates a new, higher version, so it can overwrite another client's write that landed in between.

### 10.5 Deadlines

Each request has one deadline, passed to replicas in the gRPC call. A replica drops work whose deadline has already passed. Coordinators do not retry inside a request, because hints and repair already cover missed replicas.

### 10.6 Hot keys

Adding nodes does not help one very popular key, since it always maps to the same three replicas. In order of effort:

1. Merge identical reads that are in flight at the same coordinator.
2. Cache briefly at the client, if some staleness is acceptable.
3. Split the key in the application, for example `counter#0` to `counter#9`.

---

## 11. Failure detection

### 11.1 Protocol

Every second, each node picks a random peer and they exchange their tables:

| Field | Purpose |
|---|---|
| `nodeId` | Which node the entry describes |
| `generation` | Set at process start, so a restart is newer than the old process |
| `heartbeat` | Increases by one every second |
| `state` | `NORMAL`, `REBUILDING` or `LEAVING` |
| `epoch` | The config version the node is using |

For each node, the entry with the higher `(generation, heartbeat)` wins. A node is marked **down** when its heartbeat has not increased for 10 seconds on the local clock. Never compare heartbeat times between machines.

### 11.2 What it affects

- Coordinators skip nodes that look down, instead of waiting for a timeout.
- Hint replay starts when a node looks alive again.
- `REBUILDING` replicas are not used for reads.

Gossip never changes ownership.

### 11.3 Limits

- A slow node and a dead node look the same, so the detector will sometimes be wrong. The cost is a slower or failed request.
- Two nodes can disagree for a few seconds. Quorums stay correct because every coordinator uses the same owners.
- If a fixed timeout causes nodes to flap between up and down, switch to a phi accrual detector, which adapts to normal delays.

---

## 12. Hinted handoff

A hint is a write saved for a replica that missed it, so a short outage doesn't need a full repair.

### 12.1 Storage

```
hints/<targetNodeId>/hint_<sequence>.log
```

Hints are append-only files that reuse the WAL record format. A file is deleted after it has been fully replayed. Storing hints in an LSM engine would mean writing and then deleting every entry, which piles up tombstones for data that is only read once.

### 12.2 Rules

- **Hints never count toward `W`.** They are stored on the coordinator, which may not own the key, so reads would not look there.
- Hints keep the original version. Replaying them late or twice is harmless.
- Hints are stored only for writes that reached `W`.
- Hints expire after 3 hours, and each target has a size limit. Expired or dropped hints are left for anti-entropy.
- Replay starts when gossip sees the target again. It is rate-limited so a recovering node isn't overloaded.
- After a crash during replay, the whole file is replayed again.

### 12.3 What hints don't cover

If the coordinator dies, its hints may die with it. Hints make recovery faster, but correctness never depends on them. Anti-entropy is the safety net.

---

## 13. Anti-entropy repair

Repair finds differences that read repair and hints missed, such as keys nobody reads or outages longer than 3 hours.

### 13.1 Comparing replicas

Each partition is divided into 1024 buckets by key hash. A bucket's hash is the XOR of `hash64(key, version, tombstone flag)` over its records. XOR gives the same result in any order.

One exchange is `1024 × 8 bytes = 8 KB` per partition. A Merkle tree would only add levels above this list to skip matching areas faster, and 8 KB is small enough to send whole. Add the tree later if comparisons become slow.

### 13.2 A repair session

One replica drives the repair of a partition. This is normally the first in its replica list.

1. Record the start time, and choose the cutoff used to ignore expired tombstones ([13.3](#133-expired-tombstones)).
2. Every replica scans the partition from a pinned engine view and returns its 1024 bucket hashes.
3. For each bucket that differs, collect `(key, version, tombstone flag)` lists from all replicas.
4. For each key, find the replica with the highest version. Copy that record to every replica that is behind, using the normal apply rule.
5. If all `N` replicas took part and every copy succeeded, record a **full repair** with the start time from step 1, and send that to the other replicas.

If one replica is down, repair the others anyway. That still helps, but it is *not* a full repair and does not allow tombstone GC.

Writes that arrive during a repair can cause extra differences. They only cost extra copying.

### 13.3 Expired tombstones

Replicas drop old tombstones at different times. If repair counted them, it would keep copying them back. The driver therefore sends one cutoff time, and every replica leaves tombstones older than it out of the bucket *hashes*.

When a bucket differs anyway, compare the real records, including old tombstones. If one replica has an old tombstone and another still has the value it deleted, the tombstone must win.

### 13.4 Scheduling

- Repair every partition once every 24 hours, spread evenly over the day.
- Run at most one session per node at a time, and limit its disk and network rate.
- A session that runs for more than an hour is cancelled.
- Allow manual runs, for example after a long outage.

---

## 14. Deletes and tombstone GC

### 14.1 The danger

1. A key is deleted while replica C is down. A and B store the tombstone.
2. A and B drop the tombstone to save space.
3. C comes back with the old value, and repair copies it to A and B.

The deleted data has returned.

### 14.2 When a tombstone can be dropped

Compaction may drop a tombstone only if **all** of these are true:

1. **Old enough.** It is older than `gc_grace` (10 days), measured from the time in its version.
2. **Fully repaired.** A full repair of its partition, involving all `N` replicas, *started* after the tombstone was written, allowing for clock drift.
3. **Nothing older is left locally.** No memtable contains the key. No SSTable outside this merge may contain an older version, based on its bloom filter and `minVersion`.

Rule 2 is stronger than the usual advice to "run repair within the grace period". If repair can't finish because a node is down, tombstones simply stay. Disk use grows, but deleted data doesn't return.

Rule 3 covers a case that the version-aware engine creates. An old value can arrive late and sit in the memtable while the newer tombstone is in an SSTable. Dropping the tombstone would expose the old value.

### 14.3 Settings that depend on each other

Refuse to start unless `gc_grace` is longer than the hint lifetime, the repair interval and the maximum repair session length added together. An old value still in transit could otherwise arrive after its tombstone is gone.

### 14.4 Until this is built

**Never drop tombstones before stage 5 is finished.** That wastes disk space but is always safe. Don't add tombstone dropping to `MergeAllStrategy` as an early optimization.

### 14.5 Backups

Never restore an old backup of one node into a running cluster. It may contain values whose tombstones have been dropped everywhere else. Rebuild the node from its peers.

---

## 15. Node lifecycle and dynamic membership

### 15.1 Static membership first

Stages 3 to 5 use a fixed set of nodes. Changing it means stopping the cluster. This lets us prove that replication is correct before data starts moving.

### 15.2 Node states

| State | Accepts writes | Answers reads | Meaning |
|---|---|---|---|
| `NORMAL` | Yes | Yes | Healthy |
| `REBUILDING` | Yes | **No** | Lost data and is copying it back |
| `LEAVING` | Yes | Yes | Being removed |

A node that lost its disk must not answer reads. It would say "never existed" for data it had acknowledged, which breaks quorum overlap just as a lost fsync does.

- Each data directory has an identity file with the cluster id and node id. If it is missing for a node that should already have data, the node refuses to start until an operator chooses to rebuild it.
- A rebuilding node repairs each partition against **both** other replicas, not just one. The only surviving copy of a write may be on either of them.
- The state is saved to disk, so a restart does not skip the rebuild.

### 15.3 Why joins are hard

Suppose replicas `{A, B, C}` become `{B, C, D}`. If some coordinators use the old owners while others use the new ones, a write to A and B can be missed by a read from C and D. Both think they reached a quorum.

### 15.4 Four phases

Each phase is a new config epoch. **All nodes must confirm an epoch before the next one starts**, so at most two neighbouring phases are ever active together.

| Phase | Writes must reach | Reads use | Work in this phase |
|---|---|---|---|
| 0. Stable | Quorum of old | Old | |
| 1. Copying | Quorum of old **and** quorum of new | Old | D copies the partition |
| 2. Switched | Quorum of old **and** quorum of new | New | |
| 3. Stable | Quorum of new | New | A deletes its copy |

The table shows `QUORUM`. During phases 1 and 2, a write at any other level must meet that level in both the old and new sets.

Every neighbouring pair is safe together:

- **0 and 1:** both write to a quorum of the old owners, and both read from them.
- **1 and 2:** both write to quorums of both sets, so either read set works.
- **2 and 3:** both write to a quorum of the new owners, and both read from them.

```mermaid
stateDiagram-v2
    direction LR
    [*] --> Stable
    Stable --> Copying: every node confirms
    Copying --> Switched: copy verified
    Switched --> Done: every node confirms
    Done --> [*]
    Copying --> Stable: cancel
```

### 15.5 Copying rules

- Start copying only after every node has confirmed phase 1. Otherwise a write using the old rules could be missed.
- D must combine data from a read quorum of the old owners, not just one. A write acknowledged by A and B may never have reached C.
- Copy with a pinned engine view and the normal apply rule. Finish with a repair pass before phase 2.
- A deletes its copy only after phase 3 is confirmed and all reads from phase 2 have finished.

### 15.6 Operating rules

- One membership change at a time, started by an operator with a command-line tool. The tool stores its progress so it can resume.
- Gossip never starts a change. A node that looks down for a while still owns its data.
- To replace a dead node, the operator first marks it as removed. Its id is banned, so it can't return with old data. The change then needs confirmation only from the remaining nodes.
- During phases 1 and 2, writes need more replicas, so the cluster tolerates fewer failures.
- Coming back after missing an epoch, a node must fetch the current config before serving anything.

---

## 16. APIs

### 16.1 Client API

| Method | Path | Notes |
|---|---|---|
| `PUT` | `/api/v1/kv/{key}` | Body is the raw value |
| `GET` | `/api/v1/kv/{key}` | Returns the raw value |
| `DELETE` | `/api/v1/kv/{key}` | Writes a tombstone. Succeeds even if the key does not exist. |

- **Consistency:** `?consistency=ONE`, `QUORUM` or `ALL`. The default is `QUORUM`.
- **Version token:** returned in the `X-Gecko-Version` response header and accepted in the same request header. Clients must treat it as opaque. A 404 for a deleted key also returns a token, so the client can safely write after the delete.
- **Superseded:** a write that lost to a newer version returns `X-Gecko-Superseded: true`.

| Status | Meaning |
|---|---|
| 200 | Success |
| 400 | Invalid key, consistency level or token, or a token too far in the future |
| 404 | Not found or deleted |
| 413 | Key or value too large |
| 503 | `UNAVAILABLE` or `OVERLOADED` before anything was sent. Safe to retry. |
| 504 | `TIMEOUT`. For a write, the result is unknown. |

The existing `/api/memtable/*` endpoints:

- `put`, `get`, `delete` and `bulk` stay for compatibility and call the coordinator at `QUORUM`.
- `all`, `keys` and `stats` only describe one node's active memtable. Move them to an admin path.

### 16.2 Internal API

```protobuf
syntax = "proto3";
package gecko.internal.v1;

message Header {
  string cluster_id = 1;
  uint64 epoch = 2;
  uint32 sender = 3;
}

message Version {
  fixed64 hlc = 1;
  uint32 node_id = 2;
}

message Record {
  bytes key = 1; // user key, without the partition prefix
  bytes value = 2;
  bool tombstone = 3;
  Version version = 4;
}

service Replica {
  rpc Apply(ApplyRequest) returns (ApplyResponse);
  rpc ApplyBatch(ApplyBatchRequest) returns (ApplyBatchResponse); // hints and repair
  rpc Read(ReadRequest) returns (ReadResponse);
}

service Repair {
  rpc BucketHashes(BucketHashesRequest) returns (BucketHashesResponse);
  rpc ListVersions(ListVersionsRequest) returns (stream KeyVersion);
  rpc FetchRecords(FetchRecordsRequest) returns (stream Record);
  rpc RepairCompleted(RepairCompletedRequest) returns (RepairCompletedResponse);
}

service Cluster {
  rpc Gossip(GossipMessage) returns (GossipMessage);
  rpc GetConfig(GetConfigRequest) returns (ClusterConfig);
  rpc ProposeEpoch(ProposeEpochRequest) returns (ProposeEpochResponse); // stage 6
}
```

- `ReadResponse` must separate `VALUE`, `TOMBSTONE`, `ABSENT` and `ERROR`.
- `ApplyResponse` must separate `APPLIED`, `SUPERSEDED`, `WRONG_EPOCH`, `NOT_OWNER`, `CLOCK_DRIFT` and `OVERLOADED`.
- gRPC gives us typed messages, deadlines and streaming. It needs new Maven dependencies and a code generation step.

---

## 17. Configuration

Starting values, to be tuned with measurements.

| Property | Default | Notes |
|---|---|---|
| `gecko.node.id` | none | Required. 1 to 65535. Never reused. |
| `gecko.cluster.config` | none | Path to the cluster file |
| `gecko.consistency.default` | `QUORUM` | |
| `gecko.request.timeout.ms` | `1000` | Total time for one request |
| `gecko.limits.key.bytes` | `4096` | |
| `gecko.limits.value.bytes` | `1048576` | |
| `gecko.clock.max-drift.ms` | `500` | |
| `gecko.clock.reservation.ms` | `3000` | |
| `gecko.gossip.interval.ms` | `1000` | |
| `gecko.gossip.down-after.ms` | `10000` | |
| `gecko.hints.ttl` | `3h` | |
| `gecko.hints.max-bytes-per-node` | `1GB` | |
| `gecko.repair.interval` | `24h` | |
| `gecko.repair.session-timeout` | `1h` | |
| `gecko.tombstone.gc-grace` | `10d` | |
| `memtable.max-frozen` | `4` | |
| `wal.sync.mode` | `group` | `periodic` weakens the guarantees |

`partitionCount` and `replicationFactor` belong to the cluster file, not to a single node, because every node must agree on them.

---

## 18. Failure scenarios

Assumes `N=3` and `QUORUM` for reads and writes.

| Scenario | What happens | Data lost? |
|---|---|---|
| One replica crashes | Requests continue with the other two. Hints cover the gap. | No |
| One replica loses power | Same. Group commit keeps everything it acknowledged. | No |
| Two replicas of a key are down | `QUORUM` fails with 503. `ONE` still works. | No |
| One disk is lost | The node starts as `REBUILDING` and copies from both peers | No |
| Two disks are lost before a rebuild | Writes held only by those two replicas are gone | **Yes** |
| All three nodes lose power together | Group commit keeps acknowledged writes | No |
| The coordinator dies during a write | The client sees an error, and the result is unknown | No, if never acknowledged |
| The coordinator dies holding hints | Anti-entropy repairs the replicas later | No |
| A network partition of 2 and 1 | The side with two replicas serves `QUORUM`. The other side serves only `ONE`. | No, but concurrent writes conflict |
| Two clients write one key at once | The higher version wins | **One value is dropped** |
| A clock runs more than 500 ms ahead | Other nodes reject that coordinator's writes | No |
| A clock steps back over a restart | The node waits, or refuses to start | No |
| A replica is down longer than 3 hours | Hints expire. Anti-entropy repairs it. | No |
| A replica is down longer than 10 days | Tombstones are kept until a full repair succeeds | No |
| An fsync fails | The node stops accepting writes | No |
| An SSTable is corrupt | Reads of it return an error and the other replicas answer. The operator rebuilds the node. | No |
| Disk full | Flushes fail and backpressure stops writes. Hints and repair catch up after space is freed. | No |

---

## 19. Security

Gecko has no authentication today, which is only acceptable on a private machine. Replication adds an internal port that can write any record with any version, so before running on a shared network:

- Bind the gRPC port to a private interface.
- Require mutual TLS between nodes. A cluster id prevents mistakes, not attacks.
- Add client authentication and TLS on the HTTP API.
- Protect the admin and debug endpoints, which can expose user keys and values.
- Never log values. Log keys only at debug level.
- Check every size limit before allocating memory.

---

## 20. Observability

| Metric | What it tells you |
|---|---|
| `gecko.request.latency` by operation, level and result | What clients experience |
| `gecko.replica.latency` by target node | Which replica is slow |
| `gecko.write.superseded` | Clock skew, or clients not sending tokens |
| `gecko.clock.drift.rejected` | A node with a bad clock |
| `gecko.read.repair` by blocking or background | How often replicas disagree |
| `gecko.hints.pending.bytes`, `gecko.hints.expired` | Whether outages exceed the hint window |
| `gecko.repair.last.full.age` by partition | Whether tombstone GC is blocked |
| `gecko.repair.records.fixed` | How far replicas drift |
| `gecko.tombstones.count` | Disk space held by deletes |
| `gecko.memtable.frozen`, `gecko.write.stall.duration` | Whether flushes keep up |
| `gecko.wal.sync.latency`, `gecko.wal.sync.batch.size` | Whether group commit is working |
| `gecko.view.oldest.age` | Readers keeping old files on disk |
| `gecko.node.up` by peer | Each node's view of the cluster |

**Alert on:** any fsync failure, any corruption error, rejected clock drift, a full repair older than 3 days, expired hints, and long write stalls.

`prometheus.yml` currently scrapes one node. Add every node and a `node` label.

---

## 21. Testing

### 21.1 Properties to check

1. **No lost writes.** With one writer per key, the final value is the last acknowledged one, or a later attempt whose result was unknown.
2. **Convergence.** After faults stop and repair finishes, all replicas hold identical versions.
3. **No resurrection.** A key whose last write was an acknowledged delete never returns a value.
4. **Reads never go back in time** at `QUORUM`.
5. **Order does not matter.** Applying the same records in any order, with duplicates, gives the same state.

Don't test for linearizability, because the design doesn't provide it.

### 21.2 Test layers

| Layer | Covers |
|---|---|
| **Unit** | Clock, version order, `putIfNewer`, partition hash with fixed expected values, manifest tail repair |
| **Property** | Random records applied in random orders, with flushes, compactions and restarts, compared with a simple map |
| **Crash** | The existing `CrashTest`, plus kills during compaction, rotation and `REPLACE` |
| **In-process cluster** | Three engines in one JVM with a fake network and fake clocks, driven by a fixed random seed so failures can be replayed |
| **Real cluster** | Containers with real network cuts, `kill -9`, paused processes and clock changes |
| **Benchmark** | The existing `WriteBenchmark`, plus cluster latency with a replica down |

`kill -9` does not test fsync, because the operating system still holds the data. Testing power loss needs a virtual machine that is cut off, or a layer that discards writes that were never fsynced.

### 21.3 Specific cases to write

- An old value arrives after a newer value has been flushed. The read returns the newer one, before and after compaction.
- Three replicas return a value, a tombstone and nothing. The tombstone wins if it is newest.
- A write reaches one replica and times out. Two later reads never go from the new value back to the old one.
- A node loses its unsynced data after acknowledging. This must fail with periodic fsync and pass with group commit.
- A key is deleted while one replica is down past `gc_grace`. The key stays deleted when the replica returns.
- An old value sits in the memtable while its tombstone is compacted.
- A crash happens at each step of a compaction that drops tombstones.
- A clock steps back during a restart of a node that owns none of the written keys.
- The four membership phases run under constant writes, with a crash in each phase.

---

## 22. Migration

The new format changes the record header, key encoding and sort order, so existing files can't be opened directly. A one-time offline tool converts them:

1. Stop Gecko and back up `sst` and `wal_data`.
2. Read all SSTables and WAL segments with the *old* rules, where position decides the newest value.
3. For each key, write one v2 record to a new directory. Its version is `(oldTimestamp << 16, nodeId 0)`.
4. Compare the key count and a checksum of the contents.
5. Start the new version on the new directory.

Each key has only one surviving record, so old timestamps never have to settle a conflict. All migrated versions are in the past, so any new write wins. This assumes no old timestamp is in the future. The tool should check, and stop if it finds one.

To turn a single node into a cluster, load the converted data through a coordinator, or copy it to the other nodes as a rebuild.

---

## 23. Build plan

| Stage | Builds | Difficulty | Useful result |
|---|---|---|---|
| 0 | Fixes to the current engine | Low | A safer single node |
| 1 | Version-aware engine | High | Correct under any arrival order |
| 2 | Group commit | Medium | Acknowledged means durable |
| 3 | Partitions, quorums, read repair | Medium | **A working replicated store** |
| 4 | Gossip, hinted handoff | Medium | Fast recovery from short outages |
| 5 | Anti-entropy, tombstone GC | Medium to high | Recovery from any outage, and space reclaimed |
| 6 | Dynamic membership | High | Nodes can join and leave |

### Stage 0: Fix the current engine

- [x] Commit the earlier engine changes
- [x] Fsync frozen WAL segments on the background schedule (problem 4)
- [x] Truncate a torn manifest tail on load, and refuse to start on a damaged line (problem 9)
- [x] Stop accepting writes after a failed WAL append or fsync (problem 11)
- [x] Name WAL segments with a counter (problem 12)
- [x] Stop replaying a WAL segment at its first bad record, and keep the file (problem 13)
- [x] Make the smaller cleanups in [3.2](#32-problems-that-affect-this-design)

**Done when** each fix has a test that fails without it.

### Stage 1: Version-aware engine

- [ ] `Version`, `HybridClock` and `ClockReservation`
- [ ] Record format v2, `byte[]` keys and the partition prefix
- [ ] `putIfNewer`, version-ordered merge and version-aware reads
- [ ] `ReadResult` that separates tombstones from absent keys
- [ ] `EngineView` with reference counting
- [ ] `.meta` files, `long` offsets, lock-free reads and the range iterator
- [ ] Streaming compaction on its own thread, with the atomic `REPLACE` line
- [ ] Cache view check, flush retries and the frozen memtable limit
- [ ] Handle a WAL segment that cannot be deleted (problem 17)
- [ ] `StorageEngine` as a plain class
- [ ] The migration tool

Suggested order: extract `StorageEngine`, then the format and versions, then the view, then compaction.

**Done when** the random-order property test passes with flushes, compactions and restarts, and `CrashTest` still passes.

### Stage 2: Group commit

- [ ] A sync thread per segment and `awaitDurable`
- [ ] Memtable insert after the fsync
- [ ] Failure handling

**Done when** a simulated power loss never loses an acknowledged write, and `WriteBenchmark` shows how throughput grows with the number of threads. Compare it with the 900 writes per second measured for one fsync per write.

### Stage 3: Static cluster

- [ ] Cluster config, placement tool, epoch checks and identity file
- [ ] gRPC replica service
- [ ] Coordinator with `ONE`, `QUORUM` and `ALL`
- [ ] Blocking read repair
- [ ] New client API with version tokens
- [ ] `REBUILDING` state. Until stage 5, a lost disk needs a manual full copy from both peers.
- [ ] A Docker Compose file with three nodes

**Done when** three nodes keep serving `QUORUM` while any one is killed, and the no-lost-writes and no-going-back tests pass under random faults.

### Stage 4: Fast recovery

- [ ] Gossip and the failure detector
- [ ] Hint files, replay, expiry and rate limits

Before this stage, coordinators find dead nodes through failed calls.

**Done when** a node that was down for a few minutes catches up without a repair.

### Stage 5: Full repair

- [ ] Bucket hashes and repair sessions
- [ ] Scheduling and the repair log
- [ ] Automatic rebuild of a lost node
- [ ] Tombstone GC, **last**, after everything above is tested

**Done when** replicas converge after any mix of faults, and the resurrection tests pass.

### Stage 6: Dynamic membership

- [ ] Four-phase epochs with confirmation from every node
- [ ] Partition copying
- [ ] Commands to add, remove and replace nodes

**Done when** nodes join and leave under constant load with faults in every phase, and no acknowledged write is lost.

---

## 24. Alternatives considered

### 24.1 CP with Raft

Each partition would have an elected leader and a replicated log, as in TiKV, CockroachDB and etcd.

| | AP (chosen) | CP with Raft |
|---|---|---|
| Guarantee | Convergence and fresh quorum reads | Linearizable |
| Smaller side of a partition | Can serve `ONE` | Can't write |
| Compare-and-set, counters | No | Yes |
| Concurrent writes | One is lost | Both are ordered |
| Hardest part | Many small rules that must all hold | Raft itself |
| First working version | Sooner | Later |

**Why AP:** each stage is useful on its own, and the existing engine carries over.

**Reconsider if** Gecko needs locks, counters, unique constraints or transactions. The Raft version would also use key ranges instead of hashing to support scans, one Raft group per range, a placement service, snapshots built from SSTables, and multi-version records for transactions.

### 24.2 Conflict resolution

| Option | Keeps concurrent writes | Difficulty | Decision |
|---|---|---|---|
| LWW with the system clock | No, and skew loses more | Low | Rejected |
| **LWW with HLC** | No | Medium | **Chosen** |
| Vector clocks | Yes, clients merge | High | Rejected for now |
| CRDTs | Merged automatically | High, per data type | Later, for specific types |

**Why not vector clocks.** Comparing two of them is simple. The rest is not:

- The header becomes variable-length.
- Memtables, the cache and SSTables must hold several values per key.
- Reads can't stop early, because any table may hold a conflicting value.
- The coordinator must be a replica and must read before every write. Without that, two writes with the same context can both become `[N1:2]` and one is lost anyway.
- Every client must merge values, and unmerged values pile up.

**Reconsider if** losing a concurrent update is unacceptable, as with a shopping cart. The `format` byte and the opaque token make a later change possible, though still large.

### 24.3 Other choices

| Area | Alternative | Why not now |
|---|---|---|
| Partitioning | `hash(key) % nodes` | Adding a node moves almost every key |
| | Random virtual nodes | Harder repair and streaming ([9.2](#92-why-fixed-partitions)) |
| | Key ranges | Hot spots, automatic splits and a placement service |
| Coordinator | Smart client | Better latency, but every client must track the config. Add later. |
| | Separate router | Another service to run, and no benefit over any node |
| Quorum | Sloppy | Breaks read overlap |
| Read repair | Background only | Reads can go back in time |
| Durability | Periodic fsync | Breaks quorum overlap after a power loss |
| Failure detection | Phi accrual | More complex. Add if nodes flap. |
| | Every node pings every other | Simpler, and a reasonable fallback for very small clusters |
| Hints | A separate LSM engine | Every hint would become a tombstone |
| Anti-entropy | Full Merkle tree | 8 KB per partition does not need one yet |
| Tombstone GC | Grace period alone | Depends on an operator remembering to run repair |
| Internal transport | JSON over HTTP | No streaming, larger messages |

---

## 25. Deferred work

**Engine**

- Size-tiered, then leveled compaction
- Data blocks with their own checksums, compression and a block cache
- Public range scans within a partition
- Manifest snapshots, so the file does not grow forever
- Limits on compaction disk use

**Cluster**

- Smart clients and client-side batching
- Zone-aware reads
- Linearizable reads and writes for single keys, using an extra read round before each write (the ABD algorithm). This would not provide compare-and-set.
- Compare-and-set, using Paxos or Raft per key or partition
- CRDT counters and sets
- Multiple data centres with local quorums
- Expiry times on records
- Cluster-wide backups

---

## 26. Open questions

| # | Question | Suggested answer | Needed by |
|---|---|---|---|
| 1 | Is losing one of two concurrent writes acceptable for the intended data? | Yes, for profiles, sessions and settings | Stage 1 |
| 2 | Is it acceptable that `QUORUM` writes fail when two of three replicas are down? | Yes, with `ONE` as the escape hatch | Stage 3 |
| 3 | Are 256 partitions enough forever? | Yes, up to about 75 nodes | Stage 1, because it affects stored keys |
| 4 | Are 4 KB keys and 1 MB values the right limits? | Yes, to start | Stage 1 |
| 5 | Must existing data be kept? | If not, skip the migration tool and start clean | Stage 1 |
| 6 | What write latency is acceptable on the target disks? | Measure in stage 2. The 197 ms p99 above is for one fsync per write, and group commit should be much lower. | Stage 2 |
| 7 | Will nodes run on one machine or several? | Develop on one, but test durability and failures on several | Stage 3 |

---

## 27. Glossary

| Term | Meaning |
|---|---|
| **Anti-entropy** | Background comparison and repair of replicas |
| **Coordinator** | The node handling a client request. Any node can be one. |
| **Epoch** | The version number of the cluster config |
| **Full repair** | A repair in which all `N` replicas took part and succeeded |
| **Group commit** | Many writes sharing one fsync |
| **Hint** | A write saved for a replica that missed it |
| **HLC** | Hybrid logical clock: system time plus a counter that never goes backwards |
| **LWW** | Last write wins: the highest version is kept |
| **N, W, R** | Number of replicas, write acknowledgements and read answers |
| **Partition** | One of 256 fixed groups of keys. Also a network split, where the text says "network partition". |
| **Quorum** | A majority of replicas, 2 of 3 |
| **Replica** | A node that stores a copy of a partition |
| **Superseded** | A write that arrived with a lower version than the stored one |
| **Tombstone** | A record that marks a key as deleted |
| **Version token** | An opaque version that clients send back to keep their writes in order |

## References

- DeCandia et al., *Dynamo: Amazon's Highly Available Key-value Store*, 2007
- Kulkarni et al., *Logical Physical Clocks and Consistent Snapshots in Globally Distributed Databases*, 2014 (hybrid logical clocks)
- Attiya, Bar-Noy and Dolev, *Sharing Memory Robustly in Message-Passing Systems*, 1995 (ABD)
- Hayashibara et al., *The φ Accrual Failure Detector*, 2004
- Rae et al., *Online, Asynchronous Schema Change in F1*, 2013 (the idea behind moving through safe neighbouring phases)
