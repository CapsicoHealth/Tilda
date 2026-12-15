package tilda.utils;

import static org.junit.Assert.*;

import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.Test;

import com.google.api.gax.paging.Page;
import com.google.api.services.bigquery.model.ErrorProto;
import com.google.api.services.bigquery.model.JobConfiguration;
import com.google.api.services.bigquery.model.JobConfigurationQuery;
import com.google.api.services.bigquery.model.JobReference;
import com.google.api.services.bigquery.model.JobStatistics;
import com.google.api.services.bigquery.model.JobStatistics2;
import com.google.api.services.bigquery.model.JobStatus;
import com.google.api.services.bigquery.model.TableReference;
import com.google.cloud.NoCredentials;
import com.google.cloud.bigquery.BigQuery;
import com.google.cloud.bigquery.BigQueryOptions;
import com.google.cloud.bigquery.Job;
import com.google.cloud.bigquery.JobId;
import com.google.cloud.bigquery.QueryJobConfiguration;

import tilda.utils.gcp.BQHelper;
import tilda.utils.gcp.BQHelper.BilledBytesTracker;
import tilda.utils.gcp.BQHelper.DiagnosticInfo;

public class BQHelperDiagnosticTest
  {
    private static BigQuery bigQuery(boolean denyChildren) throws Exception
      {
        return bigQuery(denyChildren, new AtomicInteger(), new AtomicInteger());
      }

    private static BigQuery bigQuery(boolean denyChildren, AtomicInteger gets, AtomicInteger lists) throws Exception
      {
        Map<String, String> jobs = new ConcurrentHashMap<String, String>();
        Method fromPb = Job.class.getDeclaredMethod("fromPb", BigQuery.class, com.google.api.services.bigquery.model.Job.class);
        fromPb.setAccessible(true);
        BigQueryOptions options = BigQueryOptions.newBuilder().setProjectId("test").setCredentials(NoCredentials.getInstance()).build();
        return (BigQuery) Proxy.newProxyInstance(BQHelperDiagnosticTest.class.getClassLoader(), new Class<?>[] { BigQuery.class }, (proxy, method, args) -> {
          if (method.getName().equals("getOptions"))
            return options;
          if (method.getName().equals("query"))
            {
              JobId id = (JobId) args[1];
              String query = ((QueryJobConfiguration) args[0]).getQuery();
              jobs.put(id.getJob(), query);
              if (query.equals("fail"))
                throw new IllegalStateException("query failed");
              return null;
            }
          if (method.getName().equals("getJob"))
            {
              gets.incrementAndGet();
              JobId id = (JobId) args[0];
              boolean child = id.getJob().startsWith("child-");
              String query = child ? "SELECT * FROM test.data.claim" : jobs.get(id.getJob());
              if (query == null || query.equals("missing"))
                return null;
              JobStatistics2 stats = new JobStatistics2().setStatementType(child ? "SELECT" : "SCRIPT")
              .setTotalBytesBilled(child ? 60L : 100L).setTotalBytesProcessed(child ? 55L : 90L);
              if (child)
                stats.setReferencedTables(Arrays.asList(new TableReference().setProjectId("test").setDatasetId("data").setTableId("claim")));
              JobStatus status = new JobStatus().setState(query.equals("running") ? "RUNNING" : "DONE");
              if (query.equals("fail"))
                status.setErrorResult(new ErrorProto().setReason("invalidQuery").setMessage("failed statement"));
              com.google.api.services.bigquery.model.Job job = new com.google.api.services.bigquery.model.Job()
              .setJobReference(new JobReference().setProjectId("test").setJobId(id.getJob()).setLocation("US"))
              .setConfiguration(new JobConfiguration().setQuery(new JobConfigurationQuery().setQuery(query)))
              .setStatus(status)
              .setStatistics(new JobStatistics().setStartTime(1000L).setEndTime(3000L).setNumChildJobs(child ? 0L : 2L).setQuery(stats));
              return fromPb.invoke(null, proxy, job);
            }
          if (method.getName().equals("listJobs"))
            {
              lists.incrementAndGet();
              if (denyChildren)
                throw new IllegalStateException("permission denied");
              List<Job> children = new ArrayList<Job>();
              for (int i = 1; i <= 2; ++i)
                {
                  com.google.api.services.bigquery.model.Job job = new com.google.api.services.bigquery.model.Job()
                  .setJobReference(new JobReference().setProjectId("test").setJobId("child-" + i).setLocation("US"));
                  children.add((Job) fromPb.invoke(null, proxy, job));
                }
              Page<Job> second = new Page<Job>() {
                public boolean hasNextPage() { return false; }
                public String getNextPageToken() { return null; }
                public Page<Job> getNextPage() { return null; }
                public Iterable<Job> iterateAll() { return children.subList(1, 2); }
                public Iterable<Job> getValues() { return children.subList(1, 2); }
              };
              return new Page<Job>() {
                public boolean hasNextPage() { return true; }
                public String getNextPageToken() { return "next"; }
                public Page<Job> getNextPage() { return second; }
                public Iterable<Job> iterateAll() { return children; }
                public Iterable<Job> getValues() { return children.subList(0, 1); }
              };
            }
          throw new UnsupportedOperationException(method.getName());
        });
      }

    @Test
    public void diagnosticsAreDisabledByDefaultWithoutChangingBilling() throws Exception
      {
        AtomicInteger gets = new AtomicInteger();
        AtomicInteger lists = new AtomicInteger();
        BigQuery bq = bigQuery(false, gets, lists);
        BilledBytesTracker tracker = new BilledBytesTracker();
        assertFalse(tracker.isDiagnosticsEnabled());
        BQHelper.runQuery(bq, "CALL procedure()", true, tracker);
        assertEquals(Long.valueOf(100), tracker.getBytesBilled());
        assertEquals(1L, tracker.getJobCount());
        assertEquals(1, gets.get()); // Aggregate billing lookup only.
        assertEquals(0, lists.get());
        try
          {
            BQHelper.getDiagnosticInfo(bq, tracker);
            fail("A tracker without diagnostic identities must not yield an empty report.");
          }
        catch (IllegalArgumentException E)
          {
            assertTrue(E.getMessage().contains("not enabled"));
          }
        assertEquals(1, gets.get());
        assertEquals(0, lists.get());
      }

    @Test
    public void enabledDiagnosticsCaptureConcurrentJobs() throws Exception
      {
        BigQuery bq = bigQuery(true);
        BilledBytesTracker tracker = new BilledBytesTracker(true);
        ExecutorService pool = Executors.newFixedThreadPool(3);
        try
          {
            List<Future<?>> work = new ArrayList<Future<?>>();
            for (int i = 0; i < 10; ++i)
              work.add(pool.submit(() -> BQHelper.runQuery(bq, "CALL procedure()", true, tracker)));
            for (Future<?> future : work)
              future.get();
            assertEquals(10L, tracker.getJobCount());
            assertEquals(Long.valueOf(1000), tracker.getBytesBilled());
            assertEquals(10, BQHelper.getDiagnosticInfo(bq, tracker).size());
          }
        finally
          {
            pool.shutdownNow();
          }
      }

    @Test
    public void reportsChildrenWithoutDoubleCounting() throws Exception
      {
        AtomicInteger gets = new AtomicInteger();
        AtomicInteger lists = new AtomicInteger();
        BigQuery bq = bigQuery(false, gets, lists);
        BilledBytesTracker tracker = new BilledBytesTracker(true);
        BQHelper.runQuery(bq, "CALL procedure()", true, tracker);
        assertEquals(1, gets.get());
        assertEquals(0, lists.get());
        List<DiagnosticInfo> diagnostics = BQHelper.getDiagnosticInfo(bq, tracker);
        assertEquals(4, gets.get());
        assertEquals(1, lists.get());
        assertEquals(3, diagnostics.size());
        assertEquals(Long.valueOf(100), tracker.getBytesBilled());
        assertEquals(diagnostics.get(0)._jobId.getJob(), diagnostics.get(1)._parentJobId);
        assertEquals("US", diagnostics.get(1)._jobId.getLocation());
        assertEquals(Collections.singletonList("test.data.claim"), diagnostics.get(1)._referencedTables);
        assertEquals(Long.valueOf(55), diagnostics.get(1)._bytesProcessed);
        String report = BQHelper.printDiagnosticInfo(diagnostics);
        assertTrue(report.contains("total bytes billed: 100"));
        assertTrue(report.contains("bytes billed: 60"));
        assertTrue(report.contains("SELECT * FROM test.data.claim"));
      }

    @Test
    public void deniedChildListingIsReportedWithoutChangingTrackedBytes() throws Exception
      {
        BigQuery bq = bigQuery(true);
        BilledBytesTracker tracker = new BilledBytesTracker(true);
        BQHelper.runQuery(bq, "CALL procedure()", true, tracker);
        List<DiagnosticInfo> diagnostics = BQHelper.getDiagnosticInfo(bq, tracker);
        assertEquals(1, diagnostics.size());
        assertTrue(diagnostics.get(0)._diagnosticError.contains("permission denied"));
        assertEquals(Long.valueOf(100), tracker.getBytesBilled());
        assertTrue(BQHelper.printDiagnosticInfo(diagnostics).contains("diagnostic incomplete"));
      }

    @Test
    public void failedAttemptsRemainInDiagnostics() throws Exception
      {
        BigQuery bq = bigQuery(false);
        BilledBytesTracker tracker = new BilledBytesTracker(true);
        assertNotNull(BQHelper.runQuery(bq, "fail", true, tracker)._e);
        List<DiagnosticInfo> diagnostics = BQHelper.getDiagnosticInfo(bq, tracker);
        assertEquals(3, diagnostics.size());
        assertEquals("fail", diagnostics.get(0)._query);
        assertTrue(diagnostics.get(0)._jobError.contains("failed statement"));
        assertEquals(Long.valueOf(100), tracker.getBytesBilled());
      }

    @Test
    public void runningJobDoesNotReportFinalBilledBytes() throws Exception
      {
        BigQuery bq = bigQuery(false);
        BilledBytesTracker tracker = new BilledBytesTracker(true);
        BQHelper.runQuery(bq, "running", true, tracker);
        List<DiagnosticInfo> diagnostics = BQHelper.getDiagnosticInfo(bq, tracker);
        assertEquals("RUNNING", diagnostics.get(0)._state);
        assertNull(diagnostics.get(0)._bytesBilled);
        assertNull(tracker.getBytesBilled());
        assertTrue(BQHelper.printDiagnosticInfo(diagnostics).contains("total bytes billed: unavailable"));
      }

    @Test
    public void missingJobIsNotTreatedAsZero() throws Exception
      {
        BigQuery bq = bigQuery(false);
        BilledBytesTracker tracker = new BilledBytesTracker(true);
        BQHelper.runQuery(bq, "missing", true, tracker);
        List<DiagnosticInfo> diagnostics = BQHelper.getDiagnosticInfo(bq, tracker);
        assertEquals(1, diagnostics.size());
        assertNull(diagnostics.get(0)._bytesBilled);
        assertEquals("missing", diagnostics.get(0)._query);
        assertTrue(BQHelper.printDiagnosticInfo(diagnostics).contains("total bytes billed: unavailable"));
        assertNull(tracker.getBytesBilled());
      }
  }