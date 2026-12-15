package tilda.db.stores;

import java.lang.reflect.Proxy;
import java.sql.DatabaseMetaData;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;

import tilda.db.Connection;

public class AdvisoryLockTest
  {
    public static void main(String[] args)
    throws Exception
      {
        Fixture fixture = new Fixture();
        Connection con = fixture.connection("jdbc:postgresql:test");
        fixture.acquired = true;
        check(con.tryAcquireAdvisoryLock("CapsAnalytics.CohortPublish:123") == true, "acquired PG lock");
        check("select pg_try_advisory_xact_lock(hashtextextended(?, 0))".equals(fixture.sql), "parameterized SQL");
        check("CapsAnalytics.CohortPublish:123".equals(fixture.key), "existing publisher key");
        check(fixture.statementClosed && fixture.resultClosed, "resources closed");

        fixture.acquired = false;
        check(con.tryAcquireAdvisoryLock("CapsAnalytics.CohortPublish:123") == false, "contended PG lock");
        con.tryAcquireAdvisoryLock("S'chema.Table'Name");
        check("S'chema.Table'Name".equals(fixture.key), "PG ID passed as a parameter");

        fixture.autoCommit = true;
        expect(IllegalStateException.class, () -> con.tryAcquireAdvisoryLock("S.T"));
        fixture.autoCommit = false;
        expect(IllegalArgumentException.class, () -> con.tryAcquireAdvisoryLock(null));
        expect(IllegalArgumentException.class, () -> con.tryAcquireAdvisoryLock(""));
        String longId = new String(new char[256]).replace('\0', 'x');
        expect(IllegalArgumentException.class, () -> con.tryAcquireAdvisoryLock(longId));
        fixture.hasRow = false;
        expect(SQLException.class, () -> con.tryAcquireAdvisoryLock("S.T"));
        fixture.hasRow = true;
        fixture.nullResult = true;
        expect(SQLException.class, () -> con.tryAcquireAdvisoryLock("S.T"));
        fixture.nullResult = false;

        Connection sqlServer = fixture.connection("jdbc:sqlserver:test");
        fixture.sqlServerResult = 0;
        fixture.updateCountBeforeResult = true;
        check(sqlServer.tryAcquireAdvisoryLock("Feature:é'123") == true, "acquired SQL Server lock");
        check(fixture.sql.contains("IF @@TRANCOUNT = 0 SELECT TOP (1) @unused = object_id FROM sys.objects")
              && fixture.sql.contains("sys.sp_getapplock") && fixture.sql.contains("@Resource = ?")
              && fixture.sql.contains("@LockOwner = 'Transaction'") && fixture.sql.contains("@LockMode = 'Exclusive'")
              && fixture.sql.contains("@LockTimeout = 0") && fixture.sql.contains("@DbPrincipal = 'public'"), "SQL Server lock options");
        check("Feature:é'123".equals(fixture.key) && fixture.nationalString, "SQL Server ID passed as Unicode parameter");
        check(fixture.statementClosed && fixture.resultClosed, "SQL Server resources closed");
        fixture.updateCountBeforeResult = false;
        fixture.sqlServerResult = 1;
        check(sqlServer.tryAcquireAdvisoryLock("S.T") == true, "SQL Server success code 1");
        fixture.sqlServerResult = -1;
        check(sqlServer.tryAcquireAdvisoryLock("S.T") == false, "SQL Server contention");
        for (int result : new int[] { -2, -3, -999, 2 })
          {
            fixture.sqlServerResult = result;
            expect(SQLException.class, () -> sqlServer.tryAcquireAdvisoryLock("S.T"));
          }
        fixture.hasRow = false;
        expect(SQLException.class, () -> sqlServer.tryAcquireAdvisoryLock("S.T"));
        fixture.hasRow = true;
        fixture.nullResult = true;
        expect(SQLException.class, () -> sqlServer.tryAcquireAdvisoryLock("S.T"));
        fixture.nullResult = false;
        fixture.noResult = true;
        expect(SQLException.class, () -> sqlServer.tryAcquireAdvisoryLock("S.T"));
        fixture.noResult = false;
        fixture.autoCommit = true;
        expect(IllegalStateException.class, () -> sqlServer.tryAcquireAdvisoryLock("S.T"));
        fixture.autoCommit = false;
        expect(IllegalArgumentException.class, () -> sqlServer.tryAcquireAdvisoryLock(null));
        expect(IllegalArgumentException.class, () -> sqlServer.tryAcquireAdvisoryLock(""));
        expect(IllegalArgumentException.class, () -> sqlServer.tryAcquireAdvisoryLock(longId));

        expect(UnsupportedOperationException.class, () -> fixture.connection("jdbc:bigquery:test").tryAcquireAdvisoryLock("S.T"));
      }

    private interface CheckedAction
      {
        void run() throws Exception;
      }

    private static void expect(Class<? extends Exception> type, CheckedAction action)
    throws Exception
      {
        try
          {
            action.run();
          }
        catch (Exception e)
          {
            if (type.isInstance(e) == true)
              return;
            throw e;
          }
        throw new AssertionError("Expected " + type.getName());
      }

    private static void check(boolean condition, String description)
      {
        if (condition == false)
          throw new AssertionError(description);
      }

    private static class Fixture
      {
        boolean autoCommit;
        boolean acquired;
        boolean hasRow = true;
        boolean nullResult;
        boolean statementClosed;
        boolean resultClosed;
        boolean nationalString;
        boolean updateCountBeforeResult;
        boolean noResult;
        int sqlServerResult;
        String sql;
        String key;

        Connection connection(String url)
        throws Exception
          {
            DatabaseMetaData metadata = (DatabaseMetaData) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[] { DatabaseMetaData.class },
              (proxy, method, args) -> {
                switch (method.getName())
                  {
                    case "getURL": return url;
                    case "getUserName": return "test";
                    case "getDatabaseProductName": return "test";
                    case "getDatabaseProductVersion": return "test";
                    default: throw new UnsupportedOperationException(method.getName());
                  }
              });
            java.sql.Connection jdbc = (java.sql.Connection) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[] { java.sql.Connection.class },
              (proxy, method, args) -> {
                switch (method.getName())
                  {
                    case "getMetaData": return metadata;
                    case "getAutoCommit": return autoCommit;
                    case "prepareStatement": sql = (String) args[0]; return statement();
                    default: throw new UnsupportedOperationException(method.getName());
                  }
              });
            return new Connection(jdbc);
          }

        PreparedStatement statement()
          {
            statementClosed = false;
            resultClosed = false;
            nationalString = false;
            return (PreparedStatement) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[] { PreparedStatement.class },
              (proxy, method, args) -> {
                switch (method.getName())
                  {
                    case "setString": check(((Integer) args[0]).intValue() == 1, "parameter index"); key = (String) args[1]; return null;
                    case "setNString": check(((Integer) args[0]).intValue() == 1, "parameter index"); key = (String) args[1]; nationalString = true; return null;
                    case "executeQuery": return result();
                    case "execute": return noResult == false && updateCountBeforeResult == false;
                    case "getUpdateCount": return noResult == true ? -1 : 0;
                    case "getMoreResults": return true;
                    case "getResultSet": return result();
                    case "close": statementClosed = true; return null;
                    default: throw new UnsupportedOperationException(method.getName());
                  }
              });
          }

        ResultSet result()
          {
            return (ResultSet) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[] { ResultSet.class },
              (proxy, method, args) -> {
                switch (method.getName())
                  {
                    case "next": return hasRow;
                    case "getBoolean": return acquired;
                    case "getInt": return sqlServerResult;
                    case "wasNull": return nullResult;
                    case "close": resultClosed = true; return null;
                    default: throw new UnsupportedOperationException(method.getName());
                  }
              });
          }
      }
  }