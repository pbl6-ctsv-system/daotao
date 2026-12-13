package pbl6.daotao.sync;
import java.sql.*;import java.time.*;import java.nio.file.*;import java.util.*;import java.util.concurrent.*;import java.util.concurrent.atomic.*;
import org.junit.jupiter.api.*;import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;import org.junit.jupiter.params.provider.ValueSource;
import com.fasterxml.jackson.databind.*;
import static org.assertj.core.api.Assertions.*;
class CtReaderIT {
 @TempDir Path directory;static final ObjectMapper JSON=new ObjectMapper();static final UUID E=UUID.fromString("22222222-aaaa-4444-bbbb-222222222222");
 static CtBinding binding(){return new CtBinding(new CtCatalog().resource("ethnicities"),r->JSON.createObjectNode().put("code",r.getString("MaDanToc")).put("name",r.getString("TenDanToc")));}
 @BeforeAll
 static void setup() throws Exception {
  SyncSourceTestDatabase.prepareCleanLatestSchema();
  try (var c = SyncSourceTestDatabase.open()) {
   CtBootstrap.verifyKey(c, binding().resource());
   assertThat(SyncSourceTestDatabase.scalarLong(c,
           "SELECT COUNT(*) FROM sys.change_tracking_tables WHERE object_id=OBJECT_ID(N'dbo.DanToc')"))
           .as("V5 enables Change Tracking on DanToc").isOne();
  }
 }
 @BeforeEach void reset()throws Exception{try(var c=SyncSourceTestDatabase.open();var s=c.createStatement()){SyncSourceTestDatabase.guard(c);s.execute("DELETE dbo.DanToc");}}
 static long insert(Connection c,String suffix)throws Exception{try(var s=c.prepareStatement("INSERT dbo.DanToc(MaDanToc,TenDanToc) VALUES(?,N'Dân tộc giả lập');SELECT CAST(SCOPE_IDENTITY() AS bigint)")){s.setString(1,"P02-"+UUID.randomUUID()+"-"+suffix);try(var r=s.executeQuery()){r.next();return r.getLong(1);}}}
 CtRequest full(int limit){return new CtRequest(null,null,limit,null);}
 @ParameterizedTest @ValueSource(booleans = {false, true})
 void unitsSnapshotKeepsPreUpdateValuesUntilTheFollowingDelta(boolean incremental) throws Exception {
  var units = SisResourceMapper.binding("units");
  var ds = SyncSourceTestDatabase.dataSource();
  try (var writer = SyncSourceTestDatabase.open(); var sql = writer.createStatement()) {
   sql.executeUpdate("DELETE dbo.DonVi WHERE MaDV=N'SNAP'");
   sql.executeUpdate("INSERT dbo.DonVi(MaDV, LuuTru, dang_hoat_dong) VALUES (N'SNAP', N'initial', 1)");
   CtRequest req;
   if (incremental) {
    var baseUpper = new AtomicLong();
    new CtSnapshotReader(ds, E, Clock.systemUTC()).read(units, full(10),
            meta -> baseUpper.set(Long.parseLong(meta.toVersion())), ignored -> {});
    sql.executeUpdate("UPDATE dbo.DonVi SET LuuTru=N'before', dang_hoat_dong=1 WHERE MaDV=N'SNAP'");
    req = new CtRequest(baseUpper.get(), E, 10, null);
   } else {
    sql.executeUpdate("UPDATE dbo.DonVi SET LuuTru=N'before', dang_hoat_dong=1 WHERE MaDV=N'SNAP'");
    req = full(10);
   }
   var reader = new CtSnapshotReader(ds, E, Clock.systemUTC()) {
    @Override protected void afterUpperVersionCaptured(Connection c, long upper) throws SQLException {
     sql.executeUpdate("UPDATE dbo.DonVi SET LuuTru=N'after', dang_hoat_dong=0 WHERE MaDV=N'SNAP'");
    }
   };
   var seen = new ArrayList<JsonNode>();
   var upper = new AtomicLong();
   reader.read(units, req, meta -> {
    assertThat(meta.mode()).isEqualTo(incremental ? "incremental" : "full");
    upper.set(Long.parseLong(meta.toVersion()));
   }, seen::add);
   assertThat(seen).hasSize(1);
   assertThat(seen.getFirst().at("/data/archive_status").textValue()).isEqualTo("before");
   assertThat(seen.getFirst().at("/data/is_active").booleanValue()).isTrue();
   seen.clear();
   new CtSnapshotReader(ds, E, Clock.systemUTC()).read(units, new CtRequest(upper.get(), E, 10, null),
           meta -> assertThat(meta.mode()).isEqualTo("incremental"), seen::add);
   assertThat(seen).hasSize(1);
   assertThat(seen.getFirst().at("/data/archive_status").textValue()).isEqualTo("after");
   assertThat(seen.getFirst().at("/data/is_active").booleanValue()).isFalse();
  }
 }
 @Test void snapshotUpperCoversLateCommitWithoutLosingOrLeakingTheRow()throws Exception {
  var upper=new CountDownLatch(1);var proceed=new CountDownLatch(1);var captured=new AtomicLong();var executor=Executors.newSingleThreadExecutor();
  try(var writer=SyncSourceTestDatabase.open();var store=new DiskExportStore(directory.resolve("late"),Clock.systemUTC())){
   writer.setAutoCommit(false);long id=insert(writer,"LATE");
   var reader=new CtSnapshotReader(SyncSourceTestDatabase.dataSource(),E,Clock.systemUTC()){@Override protected void afterUpperVersionCaptured(Connection c,long u)throws Exception{captured.set(u);upper.countDown();if(!proceed.await(10,TimeUnit.SECONDS))throw new IllegalStateException("Barrier expired");}};
   var result=executor.submit(()->store.create(binding().resource(),"ctsv",full(500),(m,s)->reader.read(binding(),full(500),m,s)));
   assertThat(upper.await(10,TimeUnit.SECONDS)).isTrue();writer.commit();proceed.countDown();JsonNode first=result.get(15,TimeUnit.SECONDS);assertThat(first.path("items").size()).isZero();
   var delta=new CtRequest(captured.get(),E,500,null);var normal=new CtSnapshotReader(SyncSourceTestDatabase.dataSource(),E,Clock.systemUTC());
   JsonNode next=store.create(binding().resource(),"ctsv",delta,(m,s)->normal.read(binding(),delta,m,s));assertThat(next.path("items").size()).isEqualTo(1);assertThat(next.path("items").get(0).path("source_id").asText()).isEqualTo(Long.toString(id));
   assertThat(CtSchema.number(next.path("items").get(0).path("change_version"))).isGreaterThan(captured.get());
  }finally{proceed.countDown();executor.shutdownNow();}
 }
 @Test void materializedExportSurvivesSourceUpdateDeleteAndDeltaKeepsTombstone()throws Exception{
  long a,b;try(var c=SyncSourceTestDatabase.open()){a=insert(c,"A");b=insert(c,"B");}
  var reader=new CtSnapshotReader(SyncSourceTestDatabase.dataSource(),E,Clock.systemUTC());
  try(var store=new DiskExportStore(directory.resolve("stable"),Clock.systemUTC())){
   var page=store.create(binding().resource(),"ctsv",full(1),(m,s)->reader.read(binding(),full(1),m,s));long u=CtSchema.number(page.path("to_version"));
   try(var c=SyncSourceTestDatabase.open();var s=c.createStatement()){s.execute("UPDATE dbo.DanToc SET TenDanToc=N'Changed' WHERE DanTocID="+a+";DELETE dbo.DanToc WHERE DanTocID="+b);}
   var second=store.next(page.path("next_cursor").asText(),"ctsv","ethnicities",E);assertThat(second.path("items").get(0).path("source_id").asText()).isEqualTo(Long.toString(b));assertThat(second.path("items").get(0).path("data").path("name").asText()).isEqualTo("Dân tộc giả lập");
   var request=new CtRequest(u,E,500,null);var delta=store.create(binding().resource(),"ctsv",request,(m,s)->reader.read(binding(),request,m,s));
   assertThat(delta.path("items").size()).isEqualTo(2);assertThat(delta.path("items").get(1).path("operation").asText()).isEqualTo("delete");assertThat(delta.path("items").get(1).path("data").isNull()).isTrue();
  }
 }
 @Test void sourceRollbackAndReadFailureNeverCreateFalseRowsOrManifest()throws Exception{
  try(var c=SyncSourceTestDatabase.open()){c.setAutoCommit(false);insert(c,"ROLLBACK");c.rollback();}
  var normal=new CtSnapshotReader(SyncSourceTestDatabase.dataSource(),E,Clock.systemUTC());
  try(var store=new DiskExportStore(directory.resolve("failure"),Clock.systemUTC())){
   var empty=store.create(binding().resource(),"ctsv",full(500),(m,s)->normal.read(binding(),full(500),m,s));assertThat(empty.path("items").isEmpty()).isTrue();assertThat(CtSchema.number(empty.path("to_version"))).isGreaterThanOrEqualTo(0);assertThat(store.active()).isZero();
   try(var c=SyncSourceTestDatabase.open()){insert(c,"KEEP-1");insert(c,"KEEP-2");}
   store.create(binding().resource(),"ctsv",full(1),(m,s)->normal.read(binding(),full(1),m,s));
   var broken=new CtSnapshotReader(SyncSourceTestDatabase.dataSource(),E,Clock.systemUTC()){@Override protected void afterRowRead(long id)throws Exception{throw new SQLException("Injected reader failure");}};
   long before=store.bytes();assertThatThrownBy(()->store.create(binding().resource(),"ctsv",full(500),(m,s)->broken.read(binding(),full(500),m,s))).isInstanceOfSatisfying(CtApiException.class,e->assertThat(e.code).isEqualTo("SOURCE_UNAVAILABLE"));assertThat(store.active()).isEqualTo(1);assertThat(store.bytes()).isEqualTo(before);
  }
 }

 @Test void wrongKeyBindingIsSourceNotReadyInsteadOfAnEmptyExport()throws Exception {
  var normal=binding().resource();var wrong=new CtResource(normal.resource(),normal.url(),normal.table(),"ID",normal.sqlKeyType(),normal.profile());var b=new CtBinding(wrong,binding().mapper());
  try(var store=new DiskExportStore(directory.resolve("bad-key"),Clock.systemUTC())){
   var reader=new CtSnapshotReader(SyncSourceTestDatabase.dataSource(),E,Clock.systemUTC());
   assertThatThrownBy(()->store.create(wrong,"ctsv",full(500),(m,out)->reader.read(b,full(500),m,out))).isInstanceOfSatisfying(CtApiException.class,e->assertThat(e.code).isEqualTo("SYNC_NOT_READY"));assertThat(store.active()).isZero();
  }
 }
 @Test void oneSecondTestDeadlineCancelsRealSqlReadAndRemovesPartialSpool()throws Exception {
  try(var c=SyncSourceTestDatabase.open()){insert(c,"TIMEOUT-1");insert(c,"TIMEOUT-2");insert(c,"TIMEOUT-3");}
  var normal=binding().resource();var r=new CtResource(normal.resource(),normal.url(),normal.table(),normal.primaryKey(),normal.sqlKeyType(),new CtResource.Profile(100,500,10000,8388608,1));var b=new CtBinding(r,binding().mapper());
  var rowsRead=new AtomicInteger();
  var reader=new CtSnapshotReader(SyncSourceTestDatabase.dataSource(),E,Clock.systemUTC()){@Override protected void afterRowRead(long id)throws Exception{rowsRead.incrementAndGet();Thread.sleep(450);}};
  try(var store=new DiskExportStore(directory.resolve("deadline"),Clock.systemUTC())){
   long start=System.nanoTime();assertThatThrownBy(()->store.create(r,"ctsv",full(500),(m,out)->reader.read(b,full(500),m,out))).isInstanceOfSatisfying(CtApiException.class,e->assertThat(e.code).isEqualTo("SOURCE_UNAVAILABLE"));
   assertThat(rowsRead.get()).isBetween(2,3);
   assertThat(Duration.ofNanos(System.nanoTime()-start).toMillis()).isBetween(1000L,10000L);assertThat(store.active()).isZero();assertThat(store.bytes()).isZero();
  }
 }
 @Test void concurrentInFlightBuildersReserveSlotsAndRejectThirdWithCapacityExceeded()throws Exception {
  try(var c=SyncSourceTestDatabase.open()){insert(c,"SLOT-1");insert(c,"SLOT-2");}
  var entered=new CountDownLatch(2);var release=new CountDownLatch(1);
  var pool=Executors.newFixedThreadPool(2);
  try(var store=new DiskExportStore(directory.resolve("inflight"),Clock.systemUTC())){
   var slowReader=new CtSnapshotReader(SyncSourceTestDatabase.dataSource(),E,Clock.systemUTC()){
    @Override protected void afterUpperVersionCaptured(Connection c,long upper)throws Exception{
     entered.countDown();
     if(!release.await(15,TimeUnit.SECONDS))throw new IllegalStateException("Barrier expired");
    }
   };
   var f1=pool.submit(()->store.create(binding().resource(),"ctsv",full(1),(m,out)->slowReader.read(binding(),full(1),m,out)));
   var f2=pool.submit(()->store.create(binding().resource(),"ctsv",full(1),(m,out)->slowReader.read(binding(),full(1),m,out)));
   assertThat(entered.await(15,TimeUnit.SECONDS)).isTrue();
   var fastReader=new CtSnapshotReader(SyncSourceTestDatabase.dataSource(),E,Clock.systemUTC());
   assertThatThrownBy(()->store.create(binding().resource(),"ctsv",full(1),(m,out)->fastReader.read(binding(),full(1),m,out)))
     .isInstanceOfSatisfying(CtApiException.class,e->{assertThat(e.status).isEqualTo(503);assertThat(e.code).isEqualTo("EXPORT_CAPACITY_EXCEEDED");});
   release.countDown();
   assertThat(f1.get(15,TimeUnit.SECONDS).path("next_cursor").isTextual()).isTrue();
   assertThat(f2.get(15,TimeUnit.SECONDS).path("next_cursor").isTextual()).isTrue();
   assertThat(store.active()).isEqualTo(2);
  }finally{release.countDown();pool.shutdownNow();}
 }
}
