/* ===========================================================================
 * Copyright (C) 2020 CapsicoHealth Inc.
 * ===========================================================================
 */
package tilda.utils.gcp;

import java.io.FileNotFoundException;
import java.io.IOException;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import com.google.api.client.http.javanet.NetHttpTransport;
import com.google.api.client.json.gson.GsonFactory;
import com.google.api.client.util.Data;
import com.google.api.gax.paging.Page;
import com.google.api.services.bigquery.Bigquery;
import com.google.auth.http.HttpCredentialsAdapter;
import com.google.cloud.bigquery.BigQuery;
import com.google.cloud.bigquery.BigQuery.DatasetListOption;
import com.google.cloud.bigquery.BigQuery.TableListOption;
import com.google.cloud.bigquery.BigQueryException;
import com.google.cloud.bigquery.BigQueryOptions;
import com.google.cloud.bigquery.Clustering;
import com.google.cloud.bigquery.CopyJobConfiguration;
import com.google.cloud.bigquery.Dataset;
import com.google.cloud.bigquery.DatasetInfo;
import com.google.cloud.bigquery.Field;
import com.google.cloud.bigquery.FieldList;
import com.google.cloud.bigquery.FieldValue;
import com.google.cloud.bigquery.FieldValueList;
import com.google.cloud.bigquery.FormatOptions;
import com.google.cloud.bigquery.Job;
import com.google.cloud.bigquery.JobException;
import com.google.cloud.bigquery.JobId;
import com.google.cloud.bigquery.JobInfo;
import com.google.cloud.bigquery.JobInfo.WriteDisposition;
import com.google.cloud.bigquery.JobStatistics;
import com.google.cloud.bigquery.JobStatus;
import com.google.cloud.bigquery.QueryJobConfiguration;
import com.google.cloud.bigquery.Schema;
import com.google.cloud.bigquery.StandardSQLTypeName;
import com.google.cloud.bigquery.StandardTableDefinition;
import com.google.cloud.bigquery.Table;
import com.google.cloud.bigquery.TableDataWriteChannel;
import com.google.cloud.bigquery.TableDefinition;
import com.google.cloud.bigquery.TableId;
import com.google.cloud.bigquery.TableInfo;
import com.google.cloud.bigquery.TableResult;
import com.google.cloud.bigquery.WriteChannelConfiguration;

import tilda.db.Connection;
import tilda.db.TildaMasterRuntimeMetaData;
import tilda.db.TildaObjectMetaData;
import tilda.db.metadata.ColumnMeta;
import tilda.db.metadata.SchemaMeta;
import tilda.db.metadata.TableViewMeta;
import tilda.types.ColumnDefinition;
import tilda.utils.CollectionUtil;
import tilda.utils.DateTimeUtil;
import tilda.utils.DurationUtil;
import tilda.utils.NumberFormatUtil;
import tilda.utils.TextUtil;

public class BQHelper
  {
    protected static final Logger LOG = LogManager.getLogger(BQHelper.class.getName());

    /**
     * Tracks top-level runQuery attempts, including failed attempts but excluding script child jobs.
     * Share across workers and read the complete total only after they finish. A null total means
     * statistics were unavailable or the sum overflowed. The known-byte sum can also be read while
     * workers are running, but is then only a snapshot and cannot establish completeness.
     * Detailed diagnostics are optional and disabled by default; they retain job IDs and SQL in memory.
     */
    public static final class BilledBytesTracker
      {
        private final AtomicLong    _total      = new AtomicLong();
        private final AtomicLong    _jobCount   = new AtomicLong();
        private final AtomicBoolean _incomplete = new AtomicBoolean();
        private final List<QueryAttempt> _attempts;

        public BilledBytesTracker()
          {
            this(false);
          }

        /** Enable diagnostics before submitting any queries in the tracked workflow. */
        public BilledBytesTracker(boolean enableDiagnostics)
          {
            _attempts = enableDiagnostics == true ? Collections.synchronizedList(new ArrayList<QueryAttempt>()) : null;
          }

        public boolean isDiagnosticsEnabled()
          {
            return _attempts != null;
          }

        private QueryAttempt start(String query)
          {
            _jobCount.incrementAndGet();
            if (_attempts == null)
              return null;
            QueryAttempt attempt = new QueryAttempt(query);
            _attempts.add(attempt);
            return attempt;
          }

        private List<QueryAttempt> snapshot()
          {
            synchronized (_attempts)
              {
                return new ArrayList<QueryAttempt>(_attempts);
              }
          }

        private void record(Long bytes)
          {
            if (bytes == null || bytes < 0)
              {
                _incomplete.set(true);
                return;
              }
            long previous;
            do
              {
                previous = _total.get();
                if (bytes > Long.MAX_VALUE - previous)
                  {
                    _incomplete.set(true);
                    return;
                  }
              } while (_total.compareAndSet(previous, previous + bytes) == false);
          }

        public Long getBytesBilled()
          {
            return _incomplete.get() == true ? null : Long.valueOf(_total.get());
          }

        /** Sum of successfully recorded top-level job statistics; a lower bound if incomplete. */
        public long getKnownBytesBilled()
          {
            return _total.get();
          }

        public long getJobCount()
          {
            return _jobCount.get();
          }
      }

    private static final class QueryAttempt
      {
        private final String _query;
        private volatile JobId _jobId;

        private QueryAttempt(String query)
          {
            _query = query;
          }
      }

    /** One top-level query or script child. Null values mean BigQuery did not supply the metadata. */
    public static final class DiagnosticInfo
      {
        public final JobId _jobId;
        public final String _parentJobId;
        public final String _state;
        public final String _statementType;
        public final String _query;
        public final Long _startTimeMillis;
        public final Long _endTimeMillis;
        public final Long _bytesProcessed;
        public final Long _bytesBilled;
        public final Long _slotMillis;
        public final Boolean _cacheHit;
        public final List<String> _referencedTables;
        public final List<String> _scriptStack;
        public final String _jobError;
        public final String _diagnosticError;

        private DiagnosticInfo(JobId jobId, String parentJobId, Job job, String fallbackQuery, String diagnosticError)
          {
            _jobId = jobId;
            _parentJobId = parentJobId;
            JobStatus status = job == null ? null : job.getStatus();
            _state = status == null || status.getState() == null ? null : status.getState().toString();
            _jobError = status == null || status.getError() == null ? null : status.getError().toString();
            JobStatistics stats = job == null ? null : job.getStatistics();
            JobStatistics.QueryStatistics qs = stats instanceof JobStatistics.QueryStatistics ? (JobStatistics.QueryStatistics) stats : null;
            _statementType = qs == null || qs.getStatementType() == null ? null : qs.getStatementType().toString();
            _bytesProcessed = qs == null ? null : qs.getTotalBytesProcessed();
            _bytesBilled = qs == null || status == null || status.getState() != JobStatus.State.DONE ? null : qs.getTotalBytesBilled();
            _cacheHit = qs == null ? null : qs.getCacheHit();
            _startTimeMillis = stats == null ? null : stats.getStartTime();
            _endTimeMillis = stats == null ? null : stats.getEndTime();
            _slotMillis = stats == null ? null : stats.getTotalSlotMs();
            List<String> tables = new ArrayList<String>();
            if (qs != null && qs.getReferencedTables() != null)
              for (TableId table : qs.getReferencedTables())
                tables.add((table.getProject() == null ? "" : table.getProject() + ".") + table.getDataset() + "." + table.getTable());
            _referencedTables = qs == null || qs.getReferencedTables() == null ? null : Collections.unmodifiableList(tables);
            List<String> stack = new ArrayList<String>();
            String stackText = null;
            if (stats != null && stats.getScriptStatistics() != null && stats.getScriptStatistics().getStackFrames() != null)
              for (JobStatistics.ScriptStatistics.ScriptStackFrame frame : stats.getScriptStatistics().getStackFrames())
                {
                  stack.add((frame.getProcedureId() == null ? "<script>" : frame.getProcedureId()) + ":" + frame.getStartLine() + ":" + frame.getStartColumn());
                  if (frame.getText() != null)
                    stackText = frame.getText();
                }
            _scriptStack = Collections.unmodifiableList(stack);
            Object config = job == null ? null : job.getConfiguration();
            String query = config instanceof QueryJobConfiguration ? ((QueryJobConfiguration) config).getQuery() : null;
            _query = query != null ? query : fallbackQuery != null ? fallbackQuery : stackText;
            _diagnosticError = diagnosticError;
          }
      }

    /**
     * Retrieves tracked jobs and their script children via the BigQuery API, without running a
     * diagnostic query. The tracker must be dedicated to this workflow and its workers should
     * have finished; the client project must match the tracked jobs' project to list children.
     * The tracker must have been constructed with diagnostics enabled before running the queries.
     * Parent script bytes include child bytes; never sum both. Missing jobs,
     * permissions, and incomplete child listings are reported in the returned records.
     */
    public static List<DiagnosticInfo> getDiagnosticInfo(BigQuery bq, BilledBytesTracker tracker)
      {
        if (bq == null || tracker == null)
          throw new IllegalArgumentException("BigQuery and a billed-bytes tracker are required.");
        if (tracker.isDiagnosticsEnabled() == false)
          throw new IllegalArgumentException("Detailed diagnostics were not enabled on the tracker.");
        List<DiagnosticInfo> result = new ArrayList<DiagnosticInfo>();
        Set<String> visited = new HashSet<String>();
        for (QueryAttempt attempt : tracker.snapshot())
          collectDiagnosticInfo(bq, attempt._jobId, null, attempt._query, result, visited);
        return result;
      }

    private static void collectDiagnosticInfo(BigQuery bq, JobId jobId, String parentJobId, String fallbackQuery,
    List<DiagnosticInfo> result, Set<String> visited)
      {
        if (jobId == null)
          {
            result.add(new DiagnosticInfo(null, parentJobId, null, fallbackQuery, "No job ID was assigned."));
            return;
          }
        String key = String.valueOf(jobId.getProject()) + "/" + jobId.getJob();
        if (visited.add(key) == false)
          return;
        Job job = null;
        String problem = null;
        List<JobId> children = new ArrayList<JobId>();
        try
          {
            job = bq.getJob(jobId);
            if (job == null)
              problem = "Job not found; it may not have been submitted or its location may be unavailable.";
            else
              {
                if (job.getJobId() != null)
                  jobId = job.getJobId();
                JobStatistics stats = job.getStatistics();
                if (stats == null)
                  problem = "Job statistics are unavailable.";
                else if (stats.getNumChildJobs() != null && stats.getNumChildJobs() > 0
                         && jobId.getProject() != null && jobId.getProject().equals(bq.getOptions().getProjectId()) == false)
                  problem = "Cannot list child jobs: the job project differs from the BigQuery client project.";
                else if (stats.getNumChildJobs() != null && stats.getNumChildJobs() > 0)
                  for (Job child : bq.listJobs(BigQuery.JobListOption.parentJobId(jobId.getJob()), BigQuery.JobListOption.pageSize(250)).iterateAll())
                    {
                      JobId childId = child.getJobId();
                      if (childId != null)
                        {
                          JobId.Builder builder = childId.toBuilder();
                          if (childId.getProject() == null)
                            builder.setProject(jobId.getProject() == null ? bq.getOptions().getProjectId() : jobId.getProject());
                          if (childId.getLocation() == null && jobId.getLocation() != null)
                            builder.setLocation(jobId.getLocation());
                          children.add(builder.build());
                        }
                    }
                if (problem == null && stats != null && stats.getNumChildJobs() != null && stats.getNumChildJobs() > children.size())
                  problem = "Expected " + stats.getNumChildJobs() + " child jobs but found " + children.size() + ".";
                else if (stats instanceof JobStatistics.QueryStatistics && stats.getNumChildJobs() == null
                         && ((JobStatistics.QueryStatistics) stats).getStatementType() != null
                         && "SCRIPT".equals(((JobStatistics.QueryStatistics) stats).getStatementType().toString()))
                  problem = "Script child-job count is unavailable.";
              }
          }
        catch (Exception E)
          {
            problem = "Cannot retrieve job or all children: " + E.toString();
          }
        result.add(new DiagnosticInfo(jobId, parentJobId, job, fallbackQuery, problem));
        for (JobId child : children)
          collectDiagnosticInfo(bq, child, jobId.getJob(), null, result, visited);
      }

    /** Formats a diagnostic snapshot for logging. SQL and errors may contain sensitive values. */
    public static String printDiagnosticInfo(List<DiagnosticInfo> diagnostics)
      {
        if (diagnostics == null)
          throw new IllegalArgumentException("Diagnostic records are required.");
        StringBuilder out = new StringBuilder("BigQuery diagnostic report\n");
        out.append("Billed bytes for script parents include their children; do not sum both. Null means unavailable.\n");
        long total = 0;
        boolean incomplete = false;
        int topLevelCount = 0;
        for (DiagnosticInfo info : diagnostics)
          if (info._parentJobId == null)
            {
              ++topLevelCount;
              if (info._bytesBilled == null || info._bytesBilled < 0 || info._bytesBilled > Long.MAX_VALUE - total)
                incomplete = true;
              else
                total += info._bytesBilled;
            }
        out.append("Top-level jobs: ").append(topLevelCount).append("  total bytes billed: ")
           .append(incomplete == true ? "unavailable (incomplete or overflow)" : Long.toString(total)).append('\n');
        for (DiagnosticInfo info : diagnostics)
          {
            out.append("\nJob: ").append(info._jobId == null ? "<unavailable>" : info._jobId.getJob())
               .append("  project: ").append(info._jobId == null ? null : info._jobId.getProject())
               .append("  location: ").append(info._jobId == null ? null : info._jobId.getLocation())
               .append("  parent: ").append(info._parentJobId).append('\n');
            out.append("  state: ").append(info._state).append("  statement: ").append(info._statementType)
               .append("  cache hit: ").append(info._cacheHit).append('\n');
            out.append("  start: ").append(info._startTimeMillis == null ? null : Instant.ofEpochMilli(info._startTimeMillis))
               .append("  end: ").append(info._endTimeMillis == null ? null : Instant.ofEpochMilli(info._endTimeMillis))
               .append("  duration ms: ").append(info._startTimeMillis == null || info._endTimeMillis == null ? null : info._endTimeMillis - info._startTimeMillis).append('\n');
            out.append("  bytes processed: ").append(info._bytesProcessed).append("  bytes billed: ").append(info._bytesBilled)
               .append("  slot ms: ").append(info._slotMillis).append('\n');
            out.append("  referenced tables: ").append(info._referencedTables).append("  script stack: ").append(info._scriptStack).append('\n');
            if (info._jobError != null)
              out.append("  job error: ").append(info._jobError).append('\n');
            if (info._diagnosticError != null)
              out.append("  diagnostic incomplete: ").append(info._diagnosticError).append('\n');
            out.append("  SQL:\n").append(info._query == null ? "<unavailable>" : info._query).append('\n');
          }
        return out.toString();
      }

    private static void collectBilledBytes(BigQuery bq, JobId jobId, BilledBytesTracker tracker)
      {
        Long bytes = null;
        try
          {
            Job job = jobId == null ? null : bq.getJob(jobId);
            if (job != null && job.getStatus() != null && job.getStatus().getState() == JobStatus.State.DONE)
              {
                JobStatistics stats = job.getStatistics();
                if (stats instanceof JobStatistics.QueryStatistics)
                  bytes = ((JobStatistics.QueryStatistics) stats).getTotalBytesBilled();
              }
            if (bytes == null)
              LOG.warn("BigQuery billed-byte statistics are unavailable for job " + jobId);
          }
        catch (Exception E)
          {
            LOG.warn("Cannot retrieve BigQuery billed-byte statistics for job " + jobId, E);
          }
        // A script parent's statistics aggregate its child jobs; do not add the children again.
        tracker.record(bytes);
        if (bytes != null)
         LOG.debug("    - query consumed " + NumberFormatUtil.printDataSize(bytes.longValue())+" of data.");
        else
         LOG.debug("    - query consumed no data, or that information couldn't be retrieved.");

      }

    /**
     * Given the environment variable name passed in (default is {@link tilda.utils.FileUtil#_DEFAULT_ENV_VAR_NAME}),
     * looks up the value which points to a path, and then based on the project name, lookup the file
     * "[SERVICE_ACCOUNTS_CREDENTIALS_PATH]/<dataProjectName>.xxx.key.bq.json".
     * 'xxx' can be anything (and is optional) but is generally the first few characters of the original key file. This is done
     * so different keys to the same project could be used in a team while keeping file names specific to the actual key file
     * generated by GCP.
     * 
     * @param dataProjectName
     * @return An authenticated BigQuery instance
     * @throws FileNotFoundException
     * @throws IOException
     */
    public static BigQuery getBigQuery(String dataProjectName)
    throws FileNotFoundException, IOException
      {
        return BigQueryOptions.newBuilder().setCredentials(AuthHelper.getCredentials(dataProjectName, "bq")).setProjectId(dataProjectName).build().getService();
      }

    /** Creates a native BigQuery client for the project configured on a Tilda JDBC connection. */
    public static BigQuery getBigQuery(Connection con)
    throws FileNotFoundException, IOException, java.sql.SQLException
      {
        return getBigQuery(getProjectId(con));
      }

    /** Returns the BigQuery project configured as the JDBC connection catalog. */
    public static String getProjectId(Connection con)
    throws java.sql.SQLException
      {
        if (con == null)
          throw new IllegalArgumentException("A Tilda connection is required to resolve the BigQuery project.");
        String projectId = con.getCatalog();
        if (projectId == null || projectId.trim().isEmpty())
          throw new IllegalArgumentException("Cannot determine the GCP project from the BigQuery JDBC connection (catalog is empty).");
        return projectId;
      }

    /**
     * Given the environment variable name passed in (default is {@link tilda.utils.FileUtil#_DEFAULT_ENV_VAR_NAME}),
     * looks up the value which points to a path, and then based on the project name, lookup the file
     * "[SERVICE_ACCOUNTS_CREDENTIALS_PATH]/<dataProjectName>.xxx.key.bq.json".
     * 'xxx' can be anything (and is optional) but is generally the first few characters of the original key file. This is done
     * so different keys to the same project could be used in a team while keeping file names specific to the actual key file
     * generated by GCP.
     * 
     * @param envVariable
     * @param dataProjectName
     * @return An authenticated BigQuery instance
     * @throws FileNotFoundException
     * @throws IOException
     */
    public static BigQuery getBigQuery(String envVariable, String dataProjectName)
    throws FileNotFoundException, IOException
      {
        return BigQueryOptions.newBuilder().setCredentials(AuthHelper.getCredentials(envVariable, dataProjectName, "bq")).setProjectId(dataProjectName).build().getService();
      }

    /**
     * 
     * @param bq
     * @param datasetName
     * @return
     */
    public static boolean createDataset(BigQuery bq, String datasetName)
      {
        try
          {
            long T0 = System.nanoTime();
            DatasetInfo datasetInfo = DatasetInfo.newBuilder(datasetName).build();
            if (bq.create(datasetInfo) != null)
              {
                LOG.debug("BQ: created dataset '" + datasetName + "' (" + DurationUtil.printDurationMilliSeconds(System.nanoTime() - T0) + "ms)");
                return true;
              }
          }
        catch (BigQueryException e)
          {
          }
        return false;
      }

    /**
     * 
     * @param bq
     * @return
     * @throws Exception
     */
    public static List<Dataset> lookupDatasets(BigQuery bq)
    throws Exception
      {
        long T0 = System.nanoTime();
        Page<Dataset> L = bq.listDatasets(DatasetListOption.all().pageSize(250));
        LOG.debug("BQ: looked up datasets (" + DurationUtil.printDurationMilliSeconds(System.nanoTime() - T0) + "ms)");
        if (L == null)
          return new ArrayList<Dataset>();
        return (List<Dataset>) CollectionUtil.toList(L.iterateAll().iterator());
      }

    /**
     * 
     * @param bq
     * @param datasetName
     * @return
     * @throws Exception
     */
    public static List<Table> lookupTables(BigQuery bq, String datasetName)
    throws Exception
      {
        long T0 = System.nanoTime();
        Page<Table> L = bq.listTables(datasetName, TableListOption.pageSize(250));
        LOG.debug("BQ: looked up tables in dataset '" + datasetName + "' (" + DurationUtil.printDurationMilliSeconds(System.nanoTime() - T0) + "ms)");
        if (L == null)
          return new ArrayList<Table>();
        return (List<Table>) CollectionUtil.toList(L.iterateAll().iterator());
      }

    /**
     * 
     * @param bq
     * @param datasetName
     * @param tableName
     * @return
     * @throws Exception
     */
    public static Table getTable(BigQuery bq, String datasetName, String tableName)
    throws Exception
      {
        return bq.getTable(datasetName, tableName);
      }

    /**
     * Returns a job if it's done, null otherwise.
     * 
     * @param bq
     * @param jobId
     * @return
     * @throws Exception
     * @throws InterruptedException
     */
    public static Job checkJobDone(BigQuery bq, String jobId)
    throws Exception
      {
        Job job = bq.getJob(jobId);
        if (job == null)
          throw new Exception("Job cannot be found");
        return job.isDone() == true ? job : null;
      }

    /**
     * Runs a query and returns results with automatic pagination support. This method uses BigQuery's
     * query() convenience method which handles large result sets internally by automatically creating
     * temporary tables and managing pagination.
     * 
     * The BigQuery client library handles everything automatically:
     * - Automatically creates temp tables for large results
     * - Fetches results in pages as you iterate
     * - Works seamlessly with millions/billions of rows
     * 
     * Example usage:
     * 
     * <pre>
     * JobResults jr = BQHelper.runQuery(bq, "SELECT * FROM large_table");
     * 
     * if (jr != null && jr._r != null)
     *   {
     *     for (FieldValueList row : jr._r.iterateAll())
     *       {
     *         // Process each row - pagination happens automatically
     *       }
     *   }
     * </pre>
     * 
     * @param bq BigQuery instance
     * @param q Query to execute
     * @return JobResults with paginated TableResult, or null if query fails
     */
    public static JobResults runQuery(BigQuery bq, String q, boolean returnJobAlways)
      {
        return runQuery(bq, q, returnJobAlways, null);
      }

    /** Runs a query and optionally adds its job's billed bytes to the supplied tracker. */
    public static JobResults runQuery(BigQuery bq, String q, boolean returnJobAlways, BilledBytesTracker tracker)
      {
        QueryAttempt attempt = tracker == null ? null : tracker.start(q);
        JobId jobId = null;
        try
          {
            long ts = System.nanoTime();
            LOG.debug("BIGQUERY (sync): " + q);

            // Use the convenience query() method which handles large results automatically
            // BigQuery internally creates temp tables as needed and manages pagination
            QueryJobConfiguration queryConfig = QueryJobConfiguration.newBuilder(q)
            .setUseLegacySql(false)
            .build();

            // The query() method handles everything: job creation, waiting, and pagination
            // Assign an ID when collecting so failed queries can also be looked up.
            if (tracker != null)
              {
                jobId = JobId.newBuilder().setProject(bq.getOptions().getProjectId()).setRandomJob().build();
                if (attempt != null)
                  attempt._jobId = jobId;
              }
            TableResult results = tracker == null ? bq.query(queryConfig) : bq.query(queryConfig, jobId);
            if (tracker != null && results != null && results.getJobId() != null)
              {
                jobId = results.getJobId();
                if (attempt != null)
                  attempt._jobId = jobId;
              }
            if (results != null)
              {
                LOG.debug("    - query completed with " + results.getTotalRows() + " total rows (auto-paginated) in " + DurationUtil.printDuration(System.nanoTime() - ts));
                return new JobResults(null, results);
              }

            // no results
            return returnJobAlways == false ? null : new JobResults(null, (TableResult) null);
          }
        catch (Exception E)
          {
            if (tracker != null && E instanceof JobException && ((JobException) E).getId() != null)
              {
                jobId = ((JobException) E).getId();
                if (attempt != null)
                  attempt._jobId = jobId;
              }
            if (E instanceof InterruptedException)
              Thread.currentThread().interrupt();
            LOG.error("Cannot execute BigQuery query:\n", E);
            return returnJobAlways == false ? null : new JobResults(null, E.getMessage());
          }
        finally
          {
            if (tracker != null)
              {
                collectBilledBytes(bq, jobId, tracker);
              }
          }
      }

    public static JobResults runQuery(BigQuery bq, String q)
      {
        return runQuery(bq, q, false);
      }



    public static Job launchQuery(BigQuery bq, String q)
      {
        LOG.debug("BIGQUERY (async): " + q);
        QueryJobConfiguration queryConfig = QueryJobConfiguration.newBuilder(q).setUseLegacySql(false).build();
        // Create a job ID so that we can safely retry.
        JobId jobId = JobId.newBuilder().build();
        JobInfo jobInfo = JobInfo.newBuilder(queryConfig).setJobId(jobId).build();
        return bq.create(jobInfo);
      }

    /**
     * For very large result sets (billions of rows), this method provides an alternative approach:
     * it writes results to a destination table and then reads directly from that table using
     * BigQuery's table read API, which is more efficient than getQueryResults() for massive datasets.
     * 
     * This is useful when you're absolutely certain the result set is enormous and want maximum control.
     * 
     * @param bq BigQuery instance
     * @param q Query to execute
     * @param tempDataset Dataset for temporary result table
     * @param tempTablePrefix Prefix for temporary table name
     * @param pageSize Number of rows to fetch per page
     * @return JobResults with paginated TableResult from direct table read
     */
    public static JobResults runQueryWithDirectTableRead(BigQuery bq, String q, boolean returnJobAlways, String tempDataset, long pageSize)
      {
        Job job = null;
        TableId destinationTable = null;
        try
          {
            long ts = System.nanoTime();
            LOG.debug("BIGQUERY (sync with direct table read): " + q);

            // Create destination table
            String tempTable = "TMP_DATA_" + System.currentTimeMillis();
            destinationTable = TableId.of(tempDataset, tempTable);
            LOG.debug("    - writing to destination table: " + tempDataset + "." + tempTable);

            QueryJobConfiguration queryConfig = QueryJobConfiguration.newBuilder(q)
            .setUseLegacySql(false)
            .setDestinationTable(destinationTable)
            .setCreateDisposition(JobInfo.CreateDisposition.CREATE_IF_NEEDED)
            .setWriteDisposition(WriteDisposition.WRITE_TRUNCATE)
            .setAllowLargeResults(true)
            .build();

            JobId jobId = JobId.newBuilder().build();
            JobInfo jobInfo = JobInfo.newBuilder(queryConfig).setJobId(jobId).build();
            job = bq.create(jobInfo);

            List<String> errMessages = new ArrayList<String>();
            if (JobHelper.completeJob(job, errMessages) != null)
              {
                LOG.debug("    - query completed, now reading from destination table");
                // Read directly from the destination table using table read API
                // This is guaranteed to work with billions of rows via pagination
                Table table = bq.getTable(destinationTable);
                TableResult results = table.list(BigQuery.TableDataListOption.pageSize(pageSize));
                if (results != null)
                  {
                    LOG.debug("    - table has " + results.getTotalRows() + " total rows (reading with page size " + pageSize + ") in " + DurationUtil.printDuration(System.nanoTime() - ts));
                    return new JobResults(job, results);
                  }
              }

            // was there a failure?
            if (errMessages.isEmpty() == false)
              throw new Exception(TextUtil.print(errMessages, "\n"));

            // just no results
            return returnJobAlways == false ? null : new JobResults(job, (TableResult) null);
          }
        catch (Exception E)
          {
            LOG.error("Cannot execute BigQuery query with direct table read:\n", E);
            return returnJobAlways == false ? null : new JobResults(job, E.getMessage());
          }
        finally
          {
            if (destinationTable != null) // Set temp table to auto-expire in 6 hours
              {
                Table table = bq.getTable(destinationTable);
                if (table != null)
                  bq.update(table.toBuilder().setExpirationTime(System.currentTimeMillis() + 1000 * 60 * 60 * 6L).build());
              }
          }
      }


    /**
     * Returns the billed bytes and cost in cents for a given job, or null if the job could be
     * located or an exception occurred internally (see logs).
     * 
     * @param bq
     * @param jobId
     * @return LongDoublePair
     */
    public static JobCostDetails getJobCostInBytesCents(BigQuery bq, String jobId)
      {
        String q = "SELECT total_bytes_billed, cost_cents, cost_cents_modeling from TILDA.BQJobDetailsView where job_id=" + TextUtil.escapeSingleQuoteForSQL(jobId) + ";";
        JobResults jr = runQuery(bq, q);
        if (jr != null)
          for (FieldValueList row : jr._r.iterateAll())
            {
              FieldValue v = row.get("total_bytes_billed");
              long bytes = v.isNull() == true ? 0 : v.getLongValue();
              v = row.get("cost_cents");
              double cost = v.isNull() == true ? 0 : v.getDoubleValue();
              v = row.get("cost_cents_modeling");
              double costModeling = v.isNull() == true ? 0 : v.getDoubleValue();
              return new JobCostDetails(bytes, cost, costModeling);
            }
        return null;
      }

    /**
     * Sets up a Writer to a BQ Table in the appropriate format. Once obtained, you can write date to the writer, and when done,
     * you can get the Job and check for completion with <code>boolean success = JobHelper.completeJob(writer.getJob());</code>
     *
     * @param bq
     * @param datasetName
     * @param tableName
     * @param format either 'csv' or 'jsonl' only
     * @return
     * @throws Exception
     */
    public static TableDataWriteChannel getTableWriterChannel(BigQuery bq, String datasetName, String tableName, String format, Schema schema, boolean truncate)
    throws Exception
      {
        TableId tableId = TableId.of(datasetName, tableName);
        FormatOptions FO = format.equalsIgnoreCase("csv") ? FormatOptions.csv()
        : format.equalsIgnoreCase("jsonl") ? FormatOptions.json()
        : null;
        if (FO == null)
          throw new Exception("Format '" + format + "' is neither 'csv' nor 'jsonl'.");

        WriteChannelConfiguration writeChannelConfiguration = WriteChannelConfiguration.newBuilder(tableId)
        .setFormatOptions(FO).setSchema(schema)
        .setWriteDisposition(truncate == true ? WriteDisposition.WRITE_TRUNCATE : WriteDisposition.WRITE_APPEND)
        .build();
        JobId jobId = JobId.newBuilder().build();
        TableDataWriteChannel channel = bq.writer(jobId, writeChannelConfiguration);
        channel.setChunkSize(4 * 1024 * 1024); // 4MB
        // == 139708 records in 3mn 4s 672ms (45,391.14 records/min)

        return channel;
      }

    public static Schema getTildaBQSchema(String SchemaName, String TableViewName)
    throws Exception
      {
        return getBQSchemaFromTilda(SchemaName, TableViewName, null);
      }

    public static Schema getBQSchemaFromTilda(String SchemaName, String TableViewName, String outputMapName)
    throws Exception
      {
        TildaObjectMetaData Obj = TildaMasterRuntimeMetaData.getTableObject(SchemaName, TableViewName);
        if (Obj == null)
          {
            LOG.warn("Cannot locate Tilda Object/View '" + SchemaName + "." + TableViewName + "', so cannot generate a BQ-compatible Schema.");
            return null;
          }

        // StringBuilder str = new StringBuilder();
        List<Field> fieldsList = new ArrayList<Field>();
        List<ColumnDefinition> cols = outputMapName == null ? Obj.getColumnDefinitions() : Obj.getOutputMapColumns(outputMapName);
        for (ColumnDefinition col : cols)
          {
            Field F = Field.newBuilder(col.getName(), StandardSQLTypeName.valueOf(col.getType().getBigQueryType()))
            .setMode(col.isCollection() == true ? Field.Mode.REPEATED : col.isNullable() == false ? Field.Mode.REQUIRED : Field.Mode.NULLABLE)
            .setDescription(col.getDescription())
            .build();
            fieldsList.add(F);
            // if (str.length()!=0)
            // str.append(", ");
            // str.append(col.getName());
          }
        // LOG.debug("Schema for "+SchemaName+"."+TableViewName+": "+str.toString());

        return Schema.of(fieldsList);
      }

    public static Schema getBQSchemaFromDB(Connection C, String SchemaName, String TableViewName)
    throws Exception
      {
        SchemaMeta S = new SchemaMeta(SchemaName);
        S.load(C, TableViewName);
        TableViewMeta tvm = S.getTableMeta(TableViewName);
        if (tvm == null)
          {
            tvm = S.getViewMeta(TableViewName);
            if (tvm == null)
              {
                LOG.debug("Cannot load meta-data from the database about " + SchemaName + "." + TableViewName + ".");
                return null;
              }
          }
        return getBQSchemaFromMeta(tvm);
      }

    public static Schema getBQSchemaFromMeta(TableViewMeta tvm)
    throws Exception
      {
        // StringBuilder str = new StringBuilder();
        List<Field> fieldsList = new ArrayList<Field>();
        List<ColumnMeta> cols = tvm.getColumnMetaList();
        for (ColumnMeta col : cols)
          {
            if (col._TildaType == null)
              throw new Exception("Column '" + col._SrcSchema + "." + col._SrcTable + "." + col._Name + "' of type '" + col._Type + "' doesn't have a TildaType!");
            Field F = Field.newBuilder(col._NameOriginal, StandardSQLTypeName.valueOf(col._TildaType.getBigQueryType()))
            .setMode(col.isArray() == true ? Field.Mode.REPEATED : col._Nullable == 1 ? Field.Mode.NULLABLE : Field.Mode.REQUIRED)
            .setDescription(col._Descr)
            .build();
            fieldsList.add(F);
            // if (str.length()!=0)
            // str.append(", ");
            // str.append(col.getName());
          }
        // LOG.debug("Schema for "+SchemaName+"."+TableViewName+": "+str.toString());

        return Schema.of(fieldsList);
      }


    public static String getSchemaColumns(Schema schema)
      {
        StringBuilder str = new StringBuilder();
        for (Field f : schema.getFields())
          {
            if (str.length() > 0)
              str.append(", ");
            str.append(f.getName() + ":" + f.getType().name());
          }
        return str.toString();
      }


    public static Schema getBQTableSchema(BigQuery bq, String datasetName, String tableName)
      {
        return bq.getTable(datasetName, tableName).getDefinition().getSchema();
      }

    /**
     * Updates a table description and any number of column descriptions with one table metadata PATCH.
     * Existing table and field metadata are retained; only SCHEMA and DESCRIPTION are included in the update mask.
     */
    public static boolean updateTableComments(BigQuery bq, String datasetName, String tableName, boolean updateTableDescription, String tableDescription,
    Map<String, String> columnDescriptions)
      {
        if (columnDescriptions == null)
          throw new IllegalArgumentException("Column descriptions are required; use an empty map for a table-description-only update.");
        Table table = bq.getTable(datasetName, tableName);
        if (table == null)
          throw new IllegalArgumentException("BigQuery table " + datasetName + "." + tableName + " was not found.");
        if ((table.getDefinition() instanceof StandardTableDefinition) == false)
          throw new IllegalArgumentException("BigQuery table " + datasetName + "." + tableName + " is not a standard table.");

        StandardTableDefinition definition = (StandardTableDefinition) table.getDefinition();
        Schema schema = definition.getSchema();
        if (schema == null)
          throw new IllegalArgumentException("BigQuery table " + datasetName + "." + tableName + " has no schema.");

        List<Field> updatedFields = new ArrayList<Field>();
        List<String> unmatchedColumns = new ArrayList<String>(columnDescriptions.keySet());
        boolean schemaChanged = false;
        for (Field field : schema.getFields())
          {
            if (columnDescriptions.containsKey(field.getName()) == false)
              {
                updatedFields.add(field);
                continue;
              }

            unmatchedColumns.remove(field.getName());
            String description = columnDescriptions.get(field.getName());
            if (java.util.Objects.equals(field.getDescription(), description) == true)
              updatedFields.add(field);
            else
              {
                updatedFields.add(field.toBuilder().setDescription(description).build());
                schemaChanged = true;
              }
          }
        if (unmatchedColumns.isEmpty() == false)
          throw new IllegalArgumentException("BigQuery table " + datasetName + "." + tableName + " has no column(s): " + String.join(", ", unmatchedColumns));

        boolean descriptionChanged = updateTableDescription == true && java.util.Objects.equals(table.getDescription(), tableDescription) == false;
        if (schemaChanged == false && descriptionChanged == false)
          return true;

        Table.Builder updatedTable = table.toBuilder();
        List<BigQuery.TableField> updateMask = new ArrayList<BigQuery.TableField>();
        if (schemaChanged == true)
          {
            updatedTable.setDefinition(definition.toBuilder().setSchema(Schema.of(updatedFields)).build());
            updateMask.add(BigQuery.TableField.SCHEMA);
          }
        if (descriptionChanged == true)
          {
            updatedTable.setDescription(tableDescription);
            updateMask.add(BigQuery.TableField.DESCRIPTION);
          }

        Table result = bq.update(updatedTable.build(), BigQuery.TableOption.fields(updateMask.toArray(new BigQuery.TableField[0])));
        return result != null;
      }

    public static void copyComments(BigQuery bq, String srcDatasetName, String srcTableName, String destDatasetName, String destTableName)
      {
        try
          {
            Table srcTable = bq.getTable(srcDatasetName, srcTableName);
            FieldList srcFields = srcTable.getDefinition().getSchema().getFields();

            Table destTable = bq.getTable(destDatasetName, destTableName);
            FieldList destFields = destTable.getDefinition().getSchema().getFields();


            List<Field> newDestFields = new ArrayList<Field>();
            for (Field f : destFields)
              {
                try
                  {
                    Field srcF = srcFields.get(f.getName());
                    if (srcF == null)
                      continue;
                    Field newField = Field.newBuilder(f.getName(), f.getType())
                    .setMode(f.getMode())
                    .setDescription(srcF.getDescription())
                    .build();
                    newDestFields.add(newField);
                  }
                catch (Exception E)
                  {
                    newDestFields.add(f);
                  }
              }
            Schema newSchema = Schema.of(newDestFields);
            Table updatedTable = destTable.toBuilder().setDefinition(StandardTableDefinition.of(newSchema)).build();
            updatedTable.update();
          }
        catch (BigQueryException e)
          {
            System.out.println("Empty column was not added. \n" + e.toString());
          }
      }

    public static interface BQCSVExporter
      {
        public String getNextCSVRecord(int i);
      }

    public static void exportCSV(BigQuery bq, String datasetName, String tableName, BQCSVExporter BQE)
    throws Exception
      {
        Schema schema = BQHelper.getTildaBQSchema(datasetName, tableName);
        TableDataWriteChannel out = BQHelper.getTableWriterChannel(bq, datasetName, tableName, "CSV", schema, true);
        BQWriter writer = new BQWriter(out);
        int i = -1;
        while (true)
          {
            String csvRecord = BQE.getNextCSVRecord(++i);
            if (TextUtil.isNullOrEmpty(csvRecord) == true)
              break;
            writer.append(csvRecord).append(System.lineSeparator());
          }
        LOG.debug("Wrote " + i + " records out to BQ.");
        writer.close();
        List<String> errMessages = new ArrayList<String>();
        if (JobHelper.completeJob(out.getJob(), errMessages) == null)
          throw new Exception("Some error occurred");
        LOG.debug("SUCCESS!");
      }

    /**
     * Sets, changes or removes the clustering specification of an existing BigQuery table <B>using the BigQuery client API</B>
     * (<code>tables.patch</code>), using the credentials of the supplied BigQuery client.
     * <P>
     * This is done through the API because BigQuery SQL has no DDL (<code>ALTER TABLE ... CLUSTER BY</code> and
     * <code>ALTER TABLE ... SET OPTIONS(clustering_fields=...)</code> are both rejected) to change the clustering of an existing table.
     * <P>
     * After the update, the table is re-read and the resulting clustering verified against what was requested.
     *
     * @param bq an authenticated BigQuery instance
     * @param datasetName the dataset (Tilda schema) name
     * @param tableName the table name
     * @param clusterColumns the ordered list of clustering columns. If null or empty, clustering is removed.
     * @throws Exception if the table doesn't exist, isn't a regular table, or the clustering after the update doesn't match.
     */
    public static void setClustering(BigQuery bq, String datasetName, String tableName, List<String> clusterColumns)
    throws Exception
      {
        List<String> wanted = clusterColumns == null ? new ArrayList<String>() : clusterColumns;
        Table table = bq.getTable(datasetName, tableName);
        if (table == null)
          throw new Exception("Cannot set clustering: table " + datasetName + "." + tableName + " was not found in BigQuery.");
        if ((table.getDefinition() instanceof StandardTableDefinition) == false)
          throw new Exception("Cannot set clustering: " + datasetName + "." + tableName + " is not a regular BigQuery table.");

        StandardTableDefinition def = table.getDefinition();
        LOG.info("Setting clustering of BigQuery table " + datasetName + "." + tableName + " to " + (wanted.isEmpty() ? "[none]" : wanted.toString()) + " through the BigQuery API (tables.patch).");
        if (wanted.isEmpty() == true)
          clearClustering(bq, datasetName, tableName);
        else
          bq.update(table.toBuilder().setDefinition(def.toBuilder().setClustering(Clustering.newBuilder().setFields(wanted).build()).build()).build());

        // Verifying.
        Table updated = bq.getTable(datasetName, tableName);
        if (updated == null || (updated.getDefinition() instanceof StandardTableDefinition) == false)
          throw new Exception("Cannot verify clustering: table " + datasetName + "." + tableName + " was not found or is not a regular BigQuery table.");
        StandardTableDefinition updatedDef = updated.getDefinition();
        List<String> actual = updatedDef.getClustering() == null || updatedDef.getClustering().getFields() == null
        ? new ArrayList<String>()
        : updatedDef.getClustering().getFields();
        boolean same = actual.size() == wanted.size();
        for (int i = 0; same == true && i < wanted.size(); ++i)
          same = actual.get(i).equalsIgnoreCase(wanted.get(i));
        if (same == false)
          throw new Exception("The clustering of " + datasetName + "." + tableName + " was requested as " + wanted + " through the BigQuery API but is reported as " + actual
          + ". The table needs to be migrated manually.");
      }

    /** Sends an explicit null field because the Cloud BigQuery client omits nulls from its patch body. */
    private static void clearClustering(BigQuery bq, String datasetName, String tableName)
    throws IOException
      {
        String projectId = bq.getOptions().getProjectId();
        HttpCredentialsAdapter credentials = new HttpCredentialsAdapter(bq.getOptions().getCredentials());
        Bigquery api = new Bigquery.Builder(new NetHttpTransport(), new GsonFactory(), request -> {
          credentials.initialize(request);
          request.setConnectTimeout(80000);
          request.setReadTimeout(80000);
        }).setRootUrl(bq.getOptions().getResolvedApiaryHost("bigquery")).setApplicationName("Tilda").build();
        com.google.api.services.bigquery.model.Table patch = new com.google.api.services.bigquery.model.Table()
        .setClustering(Data.nullOf(com.google.api.services.bigquery.model.Clustering.class));
        api.tables().patch(projectId, datasetName, tableName, patch).execute();
      }

    public static boolean createTable(BigQuery bq, String datasetName, String tableName, Schema schema)
      {
        try
          {
            TableId tableId = TableId.of(datasetName, tableName);
            TableDefinition tableDefinition = StandardTableDefinition.of(schema);
            TableInfo tableInfo = TableInfo.newBuilder(tableId, tableDefinition).build();
            bq.create(tableInfo);
            return true;
          }
        catch (BigQueryException e)
          {
            LOG.error(e);
          }
        LOG.debug("Table '" + datasetName + "." + tableName + "' not created");
        return false;
      }

    /**
     * Use this method carefully as it will truncate all contents of a table without an easy way to restore the data. Do note
     * that BigQuery does create shadow versions of tables for up to 24 or 48h, so technically, data COULD be recovered if acted
     * upon quickly. See https://cloud.google.com/bigquery/docs/samples/bigquery-undelete-table for documentation!
     * 
     * @param bq
     * @param datasetName
     * @param tableName
     * @return
     */
    public static boolean truncateTable_BE_CAREFUL_WITH_THIS_ONE(BigQuery bq, String datasetName, String tableName)
      {
        try
          {
            JobResults results = runQuery(bq, "TRUNCATE TABLE " + datasetName + "." + tableName);
            return results != null;
          }
        catch (BigQueryException e)
          {
            LOG.error(e);
          }
        LOG.debug("Table '" + datasetName + "." + tableName + "' not truncated");
        return false;
      }

    /**
     * Use this method carefully as it will delete/drop the table without an easy way to restore the data. Do note
     * that BigQuery does create shadow versions of tables for up to 24 or 48h, so technically, data COULD be recovered if acted
     * upon quickly. See https://cloud.google.com/bigquery/docs/samples/bigquery-undelete-table for documentation!
     * 
     * @param bq
     * @param datasetName
     * @param tableName
     * @return
     */
    public static boolean deleteTable_BE_CAREFUL_WITH_THIS_ONE(BigQuery bq, String datasetName, String tableName)
      {
        try
          {
            return bq.delete(TableId.of(datasetName, tableName));
          }
        catch (BigQueryException e)
          {
            LOG.error(e);
          }
        LOG.debug("Table '" + datasetName + "." + tableName + "' not deleted");
        return false;
      }

    /**
     * Undeletes a table based on a snapshot time. As per the documentation https://cloud.google.com/bigquery/docs/samples/bigquery-undelete-table
     * one cannot undelete a table that has been re-created since. BQ will also track the most recent snapshot as per the milliseconds provided.
     * 
     * @param bq
     * @param datasetName
     * @param tableName
     * @param epochMillis
     * @return
     */
    public static boolean undeleteTable(BigQuery bq, String datasetName, String tableName, long epochMillis)
      {
        try
          {
            // Construct the restore-from tableID using a snapshot decorator.
            String snapshotTableId = String.format("%s@%d", tableName, epochMillis);

            // Construct and run a copy job.
            CopyJobConfiguration configuration = CopyJobConfiguration.newBuilder(
            // Choose a new table ID for the recovered table data.
            TableId.of(datasetName, tableName),
            TableId.of(datasetName, snapshotTableId))
            .build();

            Job job = bq.create(JobInfo.of(configuration));
            List<String> errMessages = new ArrayList<String>();
            return JobHelper.completeJob(job, errMessages) != null;
          }
        catch (BigQueryException e)
          {
            LOG.error(e);
          }
        LOG.debug("Table '" + datasetName + "." + tableName + "' could not be undeleted");
        return false;
      }

    public static boolean tableExists(BigQuery bq, String datasetName, String tableName)
      {
        try
          {
            Table table = bq.getTable(TableId.of(datasetName, tableName));
            if (table != null && table.exists() == true)
              return true;
          }
        catch (BigQueryException e)
          {
            LOG.debug(e);
          }
        LOG.debug("Table '" + datasetName + "." + tableName + "' not found");
        return false;
      }

    public static String[] getRepeatableFieldString(FieldValueList row, String fielName)
    throws Exception
      {
        FieldValue f = row.get(fielName);
        if (f == null)
          throw new Exception("Field '" + fielName + "' cannot be found");
        if (f.getAttribute() != FieldValue.Attribute.REPEATED)
          throw new Exception("Field '" + fielName + "' is not a repeatable record");
        if (f.isNull() == true)
          return null;

        List<FieldValue> values = f.getRepeatedValue();
        String[] vals = new String[values.size()];
        for (int i = 0; i < values.size(); ++i)
          vals[i] = values.get(i).getStringValue();

        return vals;
      }

    public static LocalDate[] getRepeatableFieldLocalDate(FieldValueList row, String fielName)
    throws Exception
      {
        FieldValue f = row.get(fielName);
        if (f == null)
          throw new Exception("Field '" + fielName + "' cannot be found");
        if (f.getAttribute() != FieldValue.Attribute.REPEATED)
          throw new Exception("Field '" + fielName + "' is not a repeatable record");
        if (f.isNull() == true)
          return null;

        List<FieldValue> values = f.getRepeatedValue();
        LocalDate[] vals = new LocalDate[values.size()];
        for (int i = 0; i < values.size(); ++i)
          {
            vals[i] = DateTimeUtil.parseDate(values.get(i).getStringValue());
          }

        return vals;
      }

    public static LocalDate getTimestampFieldAsLocalDate(FieldValueList row, String fielName)
    throws Exception
      {
        FieldValue f = row.get(fielName);
        if (f == null)
          throw new Exception("Field '" + fielName + "' cannot be found");
        if (f.isNull() == true)
          return null;

        return DateTimeUtil.parseDate(f.getStringValue());
      }


    /**
     * Creates a table in a JDBC destination (based on the Connection) from a BQ Schema definition
     * 
     * @param schema
     * @param C
     */
    public static void createTable(Schema schema, Connection C)
      {
        // schema.getFields()
      }

    /**
     * FUTURE HIGH-PERFORMANCE EXPORT METHOD (NOT YET IMPLEMENTED)
     * 
     * This method will provide 10-20x better performance for large table exports by:
     * 1. Using BigQuery's native export to GCS (very fast, optimized at GCP level)
     * 2. Streaming data directly from GCS to target (e.g., PostgreSQL COPY)
     * 3. Avoiding JSON serialization overhead (uses binary formats like Avro/Parquet)
     * 
     * ARCHITECTURE:
     * ┌──────────┐ Export Job ┌─────┐ Stream ┌────────────┐
     * │ BigQuery │ ──────────────>│ GCS │ ─────────> │ PostgreSQL │
     * │ Table │ (Compressed) │Avro │ (Direct) │ COPY │
     * └──────────┘ ~5-10min └─────┘ ~5-10min └────────────┘
     * 
     * EXPECTED PERFORMANCE (for your 3M row × 15KB use case):
     * - Total data: ~45GB
     * - Export to GCS: ~5-10 minutes (BigQuery does this natively, very fast)
     * - Stream to PostgreSQL: ~5-10 minutes (GCS → COPY, high bandwidth)
     * - Total time: ~15-20 minutes (vs 3 hours with current API method)
     * - Throughput: 150K-200K rows/min (vs 17K rows/min currently)
     * 
     * IMPLEMENTATION PLAN:
     * 1. Export table to GCS as compressed Avro:
     * - Use BigQuery's ExtractJobConfiguration
     * - Format: Avro (best for streaming, includes schema)
     * - Compression: SNAPPY (fast decompression)
     * - Pattern: gs://bucket/export-*.avro
     * 
     * 2. Stream from GCS with Apache Avro reader:
     * - Use Google Cloud Storage client library
     * - Stream download (no local disk needed for huge files)
     * - Parse Avro records on-the-fly
     * 
     * 3. Convert to CSV and feed to PostgreSQL COPY:
     * - Convert Avro GenericRecord → CSV format
     * - Use PipedInputStream/PipedOutputStream for zero-copy streaming
     * - Feed directly to CopyManager.copyIn()
     * 
     * 4. Cleanup:
     * - Delete GCS files after successful transfer
     * - Or keep for retry/audit purposes
     * 
     * REQUIRED DEPENDENCIES (add to pom.xml when implementing):
     * 
     * <pre>
     * <!-- Apache Avro for reading BigQuery export format -->
     * <dependency>
     *   <groupId>org.apache.avro</groupId>
     *   <artifactId>avro</artifactId>
     *   <version>1.11.3</version>
     * </dependency>
     * 
     * <!-- Google Cloud Storage for file streaming -->
     * <dependency>
     *   <groupId>com.google.cloud</groupId>
     *   <artifactId>google-cloud-storage</artifactId>
     *   <version>2.29.1</version>
     * </dependency>
     * </pre>
     * 
     * EXAMPLE USAGE (when implemented):
     * 
     * <pre>
     * GCSExportConfig config = new GCSExportConfig()
     * .setBucket("my-temp-bucket")
     * .setPrefix("exports/")
     * .setCleanupAfter(true);
     * 
     * // This would stream directly from BQ → GCS → PostgreSQL
     * int rowsExported = BQHelper.exportTableViaGCS(
     * bq,
     * "project.dataset.table",
     * postgresConnection,
     * "schema.table",
     * config);
     * 
     * // Expected: 150K-200K rows/min for large tables with embeddings
     * </pre>
     * 
     * WHY THIS IS FASTER:
     * - No JSON serialization (binary Avro format)
     * - No REST API overhead (direct GCS streaming)
     * - No pagination round trips (single streaming job)
     * - BigQuery export is heavily optimized (runs server-side)
     * - GCS has very high bandwidth (multi-gigabit speeds)
     * - Can parallelize (multiple export files processed concurrently)
     * 
     * REFACTORING NOTES:
     * - Current Export.java code structure supports this well
     * - Main change: replace runQueryFast() call with exportTableViaGCS()
     * - Iterator<FieldValueList> interface can be preserved
     * - Existing CSV conversion logic can be reused
     * - CopyManager integration stays the same
     * 
     * @param bq BigQuery instance
     * @param sourceTable Fully qualified table name (project.dataset.table)
     * @param gcsConfig Configuration for GCS export (bucket, path, cleanup options)
     * @return Stream iterator that reads from GCS export
     * @throws Exception if export fails or GCS access denied
     */
    // TODO: Implement this method for 10-20x performance improvement
    // public static Iterator<FieldValueList> exportTableViaGCS(
    // BigQuery bq,
    // String sourceTable,
    // GCSExportConfig gcsConfig) throws Exception
    // {
    // throw new UnsupportedOperationException("Not yet implemented - see method documentation for implementation plan");
    // }

  }
