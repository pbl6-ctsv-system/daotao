package pbl6.daotao.sync;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;
class CtBootstrapIT {
 @Test void bootstrapMigrationValidatesExisting25PrimaryKeysAndPreservesUnits()throws Exception {
  SyncSourceTestDatabase.prepareCleanLatestSchema();
  try (var c = SyncSourceTestDatabase.open()) {
   for (var resource : ResourceSchemaTest.resources()) {
    CtBootstrap.verifyKey(c, new CtCatalog().resource(resource));
   }
   assertThat(SyncSourceTestDatabase.scalarLong(c, "SELECT COUNT(*) FROM dbo.flyway_schema_history WHERE success=1")).isEqualTo(7);
  assertThat(SyncSourceTestDatabase.scalarLong(c, "SELECT COUNT(*) FROM sys.change_tracking_tables WHERE object_id=OBJECT_ID('dbo.DonVi')")).isEqualTo(1);
  }
 }
}
