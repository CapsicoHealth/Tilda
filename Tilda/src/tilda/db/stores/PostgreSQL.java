/* ===========================================================================
 * Copyright (C) 2015 CapsicoHealth Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package tilda.db.stores;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.postgresql.core.BaseConnection;

import tilda.db.Connection;
import tilda.db.metadata.ColumnMeta;
import tilda.db.processors.ScalarRP;
import tilda.db.processors.StringRP;
import tilda.enums.AggregateType;
import tilda.enums.ColumnMode;
import tilda.enums.ColumnType;
import tilda.enums.DBStringType;
import tilda.generation.interfaces.CodeGenSql;
import tilda.generation.postgres9.PostgresType;
import tilda.parsing.parts.Column;
import tilda.parsing.parts.Index;
import tilda.parsing.parts.Index.Option;
import tilda.parsing.parts.Index.Option;
import tilda.parsing.parts.Object;
import tilda.parsing.parts.OrderBy;
import tilda.parsing.parts.Schema;
import tilda.types.Type_DatetimePrimitive;
import tilda.utils.DurationUtil.IntervalEnum;
import tilda.utils.FileUtil;
import tilda.utils.ParseUtil;
import tilda.utils.SystemValues;
import tilda.utils.TextUtil;

public class PostgreSQL extends CommonStoreImpl
  {
    public static class FullTextPhysicalIndex
      {
        public String _Name;
        public String _Method;
        public int _KeyCount;
        public int _ColumnCount;
        public boolean _FirstKeyIsArtifact;
        public boolean _Valid;
        public boolean _Ready;
      }

    public static class FullTextIndexMetadata
      {
        public boolean _ArtifactExists;
        public String _ColumnType;
        public String _Generated;
        public String _Expression;
        public final List<FullTextPhysicalIndex> _Indexes = new java.util.ArrayList<FullTextPhysicalIndex>();

        public boolean hasEquivalentGinIndex()
          {
            for (FullTextPhysicalIndex index : _Indexes)
              if ("gin".equalsIgnoreCase(index._Method) == true && index._KeyCount == 1 && index._ColumnCount == 1
              && index._FirstKeyIsArtifact == true && index._Valid == true && index._Ready == true)
                return true;
            return false;
          }

        public boolean hasIndexNamed(String name)
          {
            for (FullTextPhysicalIndex index : _Indexes)
              if (index._Name != null && index._Name.equalsIgnoreCase(name) == true)
                return true;
            return false;
          }

        public boolean matches(Index index)
          {
            return _ArtifactExists == true && "tsvector".equalsIgnoreCase(_ColumnType) == true && "s".equals(_Generated) == true
            && normalizeFullTextExpression(_Expression).equals(normalizeFullTextExpression(getFullTextExpression(index))) == true
            && hasEquivalentGinIndex() == true;
          }

        public boolean isOwnedGeneratedTsvector()
          {
            return _ArtifactExists == true && "tsvector".equalsIgnoreCase(_ColumnType) == true && "s".equals(_Generated) == true
            && _Expression != null && Pattern.compile("(?is)^\\s*to_tsvector\\s*\\(").matcher(_Expression).find() == true;
          }
      }

    @Override
    public boolean alterTableRenameFK(Connection Con, tilda.parsing.parts.ForeignKey FK, tilda.db.metadata.FKMeta oldFK)
    throws Exception
      {
        // The old name comes from the database so it is quoted to match it exactly. The new one is unquoted like in the CREATE TABLE statement.
        String Q = "ALTER TABLE " + FK._ParentObject.getShortName() + " RENAME CONSTRAINT \"" + oldFK._Name + "\" TO " + FK.getName() + ";";
        return Con.executeDDL(FK._ParentObject._ParentSchema._Name, FK._ParentObject.getBaseName(), Q);
      }

    static final Logger LOG = LogManager.getLogger(PostgreSQL.class.getName());

    @Override
    public String getName()
      {
        return "PostgreSQL";
      }


    protected static final String[] _NODATA_SQL_STATES = { "23505"
    };

    @Override
    public String[] getConnectionNoDataStates()
      {
        return _NODATA_SQL_STATES;
      }

    protected static final String[] _LOCK_CONN_ERROR_SUBSTR = { "deadlocked on lock", "lock request time out", "lock inconsistency found", "connection reset", "connection is closed"
    };

    @Override
    public String[] getConnectionLockMsgs()
      {
        return _LOCK_CONN_ERROR_SUBSTR;
      }

    @Override
    public boolean tryAcquireAdvisoryLock(Connection con, String lockId)
    throws Exception
      {
        DBType.validateAdvisoryLock(con, lockId);

        try (PreparedStatement ps = con.prepareStatement("select pg_try_advisory_xact_lock(hashtextextended(?, 0))"))
          {
            ps.setString(1, lockId);
            try (ResultSet rs = ps.executeQuery())
              {
                if (rs.next() == false)
                  throw new SQLException("PostgreSQL did not return an advisory lock result");
                boolean acquired = rs.getBoolean(1);
                if (rs.wasNull() == true)
                  throw new SQLException("PostgreSQL returned a null advisory lock result");
                return acquired;
              }
          }
      }

    /**
     * Postgres Cancellation codes, from <A href="https://www.postgresql.org/docs/11/errcodes-appendix.html">https://www.postgresql.org/docs/11/errcodes-appendix.html</A>
     * <P>
     * <UL>
     * <LI><B>57000</B>: operator_intervention.</LI>
     * <LI><B>57014</B>: query_canceled.</LI>
     * <LI><B>57P01</B>: admin_shutdown.</LI>
     * <LI><B>57P02</B>: crash_shutdown.</LI>
     * <LI><B>57P03</B>: cannot_connect_now.</LI>
     * <LI><B>57P04</B>: database_dropped.</LI>
     * </UL>
     */
    protected static final String[] _CANCEL_SQL_STATES = { "57000", "57014", "57P01", "57P02", "57P03", "57P04"
    };

    @Override
    public String[] getConnectionCancelStates()
      {
        return _CANCEL_SQL_STATES;
      }

    @Override
    public String getCurrentTimestampStr()
      {
        return "statement_timestamp()";
      }

    @Override
    public String getCurrentDateTimeStr()
      {
        return "(statement_timestamp() at time zone 'utc')::timestamp";
      }


    @Override
    public String getCurrentDateStr()
      {
        return "current_date";
      }

    @Override
    public char getColumnQuotingStartChar()
      {
        return '"';
      }

    @Override
    public char getColumnQuotingEndChar()
      {
        return '"';
      }

    @Override
    public boolean supportsPrimaryKeys()
      {
        return true;
      }

    @Override
    public boolean supportsForeignKeys()
      {
        return true;
      }

    @Override
    public boolean supportsIndices()
      {
        return true;
      }

    @Override
    public boolean supportsVectorIndices()
      {
        return true;
      }

    @Override
    public boolean supportsVectorIndexMetadata()
      {
        return true;
      }

    @Override
    public boolean supportsSuperMetaDataQueries()
      {
        return true;
      }

    @Override
    public boolean needsSavepoint()
      {
        return true;
      }

    @Override
    public boolean supportsSelectLimit()
      {
        return true;
      }

    @Override
    public boolean supportsSelectOffset()
      {
        return true;
      }

    @Override
    public boolean supportsFilterClause()
      {
        return true;
      }

    @Override
    public boolean supportsFirstLastAggregates()
      {
        return true;
      }

    @Override
    public boolean supportsArrays()
      {
        return true;
      }


    @Override
    public String getSelectLimitClause(int Start, int Size)
      {
        if (Start <= 0 && Size <= 0)
          return "";

        StringBuilder Str = new StringBuilder();
        if (Size <= 0)
          Str.append(" LIMIT ALL");
        else
          Str.append(" LIMIT ").append(Size);
        if (Start > 0)
          Str.append(" OFFSET " + Start);

        return Str.toString();
      }

    @Override
    public String getAggregateStr(AggregateType AT)
      {
        switch (AT)
          {
            case COUNT:
              return "count";
            case AVG:
              return "avg";
            case MIN:
              return "min";
            case MAX:
              return "max";
            case SUM:
              return "sum";
            case FIRST:
              return "first";
            case LAST:
              return "last";
            case DEV:
              return "stddev";
            case VAR:
              return "variance";
            case STRING:
              return "string_agg";
            case ARRAY:
              return "array_agg";
            case ARRAYCAT:
              return "array_cat_agg";
            case ROW_NUMBER:
              return "row_number";
            case RANK:
              return "rank";
            case PERCENT_RANK:
              return "percent_rank";
            case LEAD:
              return "lead";
            case LAG:
              return "lag";
            case NTH_VALUE:
              return "nth_value";
            default:
              throw new Error("Cannot convert AggregateType " + AT + " to a database aggregate function name.");
          }
      }


    @Override
    public boolean fullIdentifierOnUpdate()
      {
        return true;
      }

    protected static tilda.generation.postgres9.Sql _SQL = new tilda.generation.postgres9.Sql();

    @Override
    public CodeGenSql getSQlCodeGen()
      {
        return _SQL;
      }

    @Override
    public DBStringType getDBStringType(int Size)
      {
        return Size <= 8 ? DBStringType.CHARACTER
        : Size <= 4090 ? DBStringType.VARCHAR
        : DBStringType.TEXT;
      }

    @Override
    public boolean isVectorTypeCompatible(Column Col, ColumnMeta CMeta)
      {
        if (Col.getType() != ColumnType.VECTOR)
          return true;
        String Modifier = Col.getTypeModifier();
        return !(("bit".equals(Modifier) && CMeta._TildaType != ColumnType.BOOLEAN)
        || ("vector".equals(Modifier) && CMeta._TildaType != ColumnType.VECTOR)
        || ("halfvec".equals(Modifier) && "HALFVECTOR".equalsIgnoreCase(CMeta._TypeSql) == false));
      }

    @Override
    public boolean supportsDDLDependencyManagement()
      {
        return true;
      }

    protected static String[] VECTOR_TYPES = new String[] { "vector", "halfvec", "bit", "sparsevec"
    };

    public String getColumnType(ColumnType T, Integer S, String typeModifier, ColumnMode M, boolean Collection, Integer Precision, Integer Scale)
      {
        if (M != ColumnMode.CALCULATED)
          {
            if (T == ColumnType.STRING)
              {
                DBStringType ST = S == null ? null : getDBStringType(S);
                return Collection == true ? "text[]"
                : ST == DBStringType.CHARACTER ? PostgresType.CHAR._SQLType + "(" + S + ")"
                : ST == DBStringType.VARCHAR ? PostgresType.STRING._SQLType + "(" + S + ")"
                : "text";
              }
            else if (T == ColumnType.VECTOR)
              {
                return (TextUtil.isNullOrEmpty(typeModifier) == true ? "vector" : typeModifier) + "(" + (S == null ? 768 : S) + ")";
              }
          }

        return PostgresType.get(T)._SQLType
        + (T == ColumnType.NUMERIC && Precision != null ? "(" + Precision + (Scale != null ? "," + Scale : "") + ")" : "")
        + (T != ColumnType.JSON && Collection == true ? "[]" : "");
      }

    // LDH-NOTE: What is the difference between getColumnType and getColumnTypeRaw????

    @Override
    public String getColumnTypeRaw(ColumnType Type, int Size, boolean Calculated, boolean isCollection, boolean MultiOverride)
      {
        if (Type == ColumnType.STRING && Calculated == false)
          {
            DBStringType DBT = getDBStringType(Size);
            return isCollection == true || MultiOverride == true ? "text"
            : DBT == DBStringType.CHARACTER ? PostgresType.CHAR._SQLType
            : DBT == DBStringType.VARCHAR ? PostgresType.STRING._SQLType
            : "text";
          }
        if (Type == ColumnType.JSON)
          return "jsonb";
        return isCollection == true ? PostgresType.get(Type)._SQLArrayType : PostgresType.get(Type)._SQLType;
      }


    @Override
    public String getHelperFunctionsScript(Connection Con, boolean Start)
    throws Exception
      {
        return FileUtil.getFileOfResourceContents("tilda/db/stores/PostgreSQL.helpers-" + (Start == true ? "start" : "end") + ".sql");
      }


    public void reCreateRole(StringBuilder Str, String Role)
    throws Exception
      {
        Role = Role.toLowerCase();
        Str.append("DO $body$\n");
        Str.append("BEGIN\n");
        Str.append("   IF NOT EXISTS (SELECT FROM pg_catalog.pg_roles WHERE rolname = " + TextUtil.escapeSingleQuoteForSQL(Role) + ")\n");
        Str.append("   THEN\n");
        Str.append("      CREATE ROLE " + Role + ";\n");
        Str.append("   END IF;\n");
        Str.append("END $body$;\n");
        // Str.append("DELETE FROM pg_catalog.pg_authid WHERE rolname='"+Role+"';\n");
        // Str.append("CREATE ROLE "+Role+";\n");
      }

    @Override
    public String getAclRolesScript(Connection Con, List<Schema> TildaList)
    throws Exception
      {
        StringBuilder Str = new StringBuilder();
        reCreateRole(Str, "tilda_app");
        reCreateRole(Str, "tilda_read_only");
        reCreateRole(Str, "tilda_reporting");

        for (Schema S : TildaList)
          {
            if (S.isCompatibleWith(getName()) == false)
              continue; // Schema is not deployed on this database (e.g., BigQuery-only schemas).
            Str.append("GRANT ALL ON SCHEMA ").append(S.getShortName()).append(" TO tilda_app;\n");
            Str.append("GRANT ALL ON ALL TABLES IN SCHEMA ").append(S.getShortName()).append(" TO tilda_app;\n");
            Str.append("GRANT ALL ON ALL FUNCTIONS IN SCHEMA ").append(S.getShortName()).append(" TO tilda_app;\n");
            Str.append("GRANT ALL ON ALL SEQUENCES IN SCHEMA ").append(S.getShortName()).append(" TO tilda_app;\n");
            Str.append("GRANT USAGE ON SCHEMA ").append(S.getShortName()).append(" TO tilda_read_only;\n");
            Str.append("GRANT SELECT ON ALL TABLES IN SCHEMA ").append(S.getShortName()).append(" TO tilda_read_only;\n");
            Str.append("GRANT EXECUTE ON ALL FUNCTIONS IN SCHEMA ").append(S.getShortName()).append(" TO tilda_read_only;\n");
            Str.append("GRANT SELECT ON ALL SEQUENCES IN SCHEMA ").append(S.getShortName()).append(" TO tilda_read_only;\n");
          }

        return Str.toString();
      }


    @Override
    protected ColumnType getSubTypeMapping(String Name, String TypeName, ColumnType TildaType)
    throws Exception
      {
        if (TypeName.startsWith("_") == true)
          TypeName = TypeName.substring(1);
        /*@formatter:off*/
        switch (TypeName)
          {
            case "int2"          : TildaType = ColumnType.SHORT         ; break;
            case "int4"          : TildaType = ColumnType.INTEGER       ; break;
            case "int8"          : TildaType = ColumnType.LONG          ; break;
            case "float4"        : TildaType = ColumnType.FLOAT         ; break;
            case "float8"        : TildaType = ColumnType.DOUBLE        ; break;
            case "numeric"       : TildaType = ColumnType.NUMERIC       ; break;
            case "uuid"          : TildaType = ColumnType.UUID          ; break;
            case "bpchar"        : TildaType = ColumnType.CHAR          ; break;
            case "text"          :
            case "varchar"       :
            case "character_data": TildaType = ColumnType.STRING        ; break;
            case "bool"          : TildaType = ColumnType.BOOLEAN       ; break;
            case "date"          : TildaType = ColumnType.DATE          ; break;
            case "timestamptz"   : TildaType = ColumnType.DATETIME      ; break;
            case "timestamp"     : TildaType = ColumnType.DATETIME_PLAIN; break;
            default: TildaType = null;
                     LOG.warn("Cannot map SQL TypeName " + TypeName + " for array column '" + Name + "'. Set to UNMAPPED column type.");
          }
        /*@formatter:on*/
        return TildaType;
      }

    @Override
    public String getJsonParametrizedQueryPlaceHolder()
      {
        return "cast(? as jsonb)";
      }


    @Override
    public void age(Connection C, StringBuilder Str, Type_DatetimePrimitive ColStart, Type_DatetimePrimitive ColEnd, IntervalEnum Type, int Count, String Operator)
      {
        Str.append(" (");
        ColEnd.getFullColumnVarForSelect(C, Str);
        Str.append(" - ");
        ColStart.getFullColumnVarForSelect(C, Str);
        Str.append(")").append(Operator).append("INTERVAL '").append(Count).append(" ").append(Type.toString()).append("'");
      }


    @Override
    public boolean alterTableComment(Connection Con, Object Obj)
    throws Exception
      {
        String Q = "COMMENT ON TABLE " + Obj.getShortName() + " IS " + TextUtil.escapeSingleQuoteForSQL(Obj._Description) + ";";
        return Con.executeDDL(Obj._ParentSchema._Name, Obj.getBaseName(), Q);
      }

    @Override
    public boolean alterTableAlterColumnComment(Connection Con, Column Col)
    throws Exception
      {
        String Q = "COMMENT ON COLUMN " + Col._ParentObject.getShortName() + ".\"" + Col.getName() + "\" IS " + TextUtil.escapeSingleQuoteForSQL(Col._Description) + ";";
        return Con.executeDDL(Col._ParentObject._ParentSchema._Name, Col._ParentObject.getBaseName(), Q);
      }

    @Override
    public void within(Connection C, StringBuilder Str, Type_DatetimePrimitive Col, Type_DatetimePrimitive ColStart, long DurationCount, IntervalEnum DurationType)
      {
        if (DurationCount >= 0)
          {
            Str.append(" (");
            Col.getFullColumnVarForSelect(C, Str);
            Str.append(" >= ");
            ColStart.getFullColumnVarForSelect(C, Str);
            Str.append(" and ");
            Col.getFullColumnVarForSelect(C, Str);
            Str.append(" < ");
            ColStart.getFullColumnVarForSelect(C, Str);
            Str.append(" + INTERVAL '").append(DurationCount).append(" ").append(DurationType.toString()).append("'");
            Str.append(")");
          }
        else
          {
            DurationCount = -DurationCount;
            Str.append(" (");
            Col.getFullColumnVarForSelect(C, Str);
            Str.append(" > ");
            ColStart.getFullColumnVarForSelect(C, Str);
            Str.append(" - INTERVAL '").append(DurationCount).append(" ").append(DurationType.toString()).append("'");
            Str.append(" and ");
            Col.getFullColumnVarForSelect(C, Str);
            Str.append(" <= ");
            ColStart.getFullColumnVarForSelect(C, Str);
            Str.append(")");
          }
      }

    @Override
    public boolean isSuperUser(Connection C)
    throws Exception
      {
        // First, let's check if the user has a "superuser" role
        // We make the assumption here that any role with "superuser" in the name has enough access rights to perform migration actions.
        String Q = "WITH RECURSIVE cte AS (\n"
        + "  SELECT oid FROM pg_roles WHERE rolname = (SELECT current_role)\n"
        + "  UNION ALL\n"
        + "  SELECT m.roleid\n"
        + "    FROM cte\n"
        + "       JOIN pg_auth_members m ON m.member = cte.oid\n"
        + ")\n"
        + "SELECT count(*) FROM cte WHERE oid::regrole::TEXT ILIKE '%superuser%'";
        ScalarRP SRP = new ScalarRP();
        C.executeSelect("SYSTEM", "CURRENT_SETTING", Q, SRP);
        if (SRP.getResult() > 0)
          return true;

        Q = "select current_setting('is_superuser');";
        StringRP RP = new StringRP();
        C.executeSelect("SYSTEM", "CURRENT_SETTING", Q, RP);
        return "on".equals(RP.getResult()) == true;
      }


    @Override
    public void cancel(Connection C)
    throws SQLException
      {
        C.unwrap(BaseConnection.class).cancelQuery();
      }

    @Override
    public int getMaxColumnNameSize()
      {
        return 63;
      }

    @Override
    public int getMaxTableNameSize()
      {
        return 63;
      }

    @Override
    public String getBackendConnectionId(Connection connection)
    throws Exception
      {
        return null;
      }

    @Override
    public boolean supportsReorg()
      {
        return true;
      }

    @Override
    public boolean reorgTable(Connection con, String schemaName, String tableName, String clusterIndexName, boolean verbose, boolean full)
    throws Exception
      {
        String Q = TextUtil.isNullOrEmpty(clusterIndexName) == true
        ? "VACUUM " + (full ? " FULL" : "") + (verbose ? " VERBOSE" : "") + " ANALYZE " + schemaName + ".\"" + tableName + "\";"
        : "CLUSTER" + (verbose ? " VERBOSE" : "") + " " + schemaName + ".\"" + tableName + "\" USING " + clusterIndexName + ";";
        return con.executeDDL(schemaName, tableName, Q);
      }

    @Override
    public boolean isCaseSentitiveSchemaTableViewNames()
      {
        return false;
      }

    public static String getFullTextColumnDefinition(Index IX)
      {
        return "\"" + IX.getFullTextDetails("postgres")._TsvectorColumn.replace("\"", "\"\"") + "\" tsvector GENERATED ALWAYS AS (" + getFullTextExpression(IX) + ") STORED";
      }

    private static String getFullTextExpression(Index IX)
      {
        StringBuilder expression = new StringBuilder("to_tsvector('")
        .append(IX.getFullTextDetails("postgres")._Configuration.replace("'", "''"))
        .append("'::regconfig, ");
        for (int i = 0; i < IX._Columns.length; ++i)
          {
            if (i > 0)
              expression.append(" || ' ' || ");
            expression.append("coalesce(\"")
            .append(IX._Columns[i].replace("\"", "\"\""))
            .append("\", '')");
          }
        expression.append(")");
        return expression.toString();
      }

    public static FullTextIndexMetadata loadFullTextIndexMetadata(Connection Con, Index IX)
    throws Exception
      {
        String Q = "SELECT format_type(a.atttypid, a.atttypmod) AS column_type, a.attgenerated AS generated_kind, "
        + "pg_get_expr(d.adbin, d.adrelid) AS generated_expression, ci.relname AS index_name, am.amname AS access_method, "
        + "i.indnkeyatts AS key_count, i.indnatts AS column_count, (i.indkey[0] = a.attnum) AS first_key_is_artifact, "
        + "i.indisvalid AS index_valid, i.indisready AS index_ready "
        + "FROM pg_class t JOIN pg_namespace n ON n.oid = t.relnamespace "
        + "JOIN pg_attribute a ON a.attrelid = t.oid "
        + "LEFT JOIN pg_attrdef d ON d.adrelid = a.attrelid AND d.adnum = a.attnum "
        + "LEFT JOIN pg_index i ON i.indrelid = t.oid AND a.attnum = ANY(i.indkey) "
        + "LEFT JOIN pg_class ci ON ci.oid = i.indexrelid LEFT JOIN pg_am am ON am.oid = ci.relam "
        + "WHERE n.nspname = ? AND t.relname = ? AND a.attname = ? AND a.attnum > 0 AND a.attisdropped = false";
        FullTextIndexMetadata metadata = new FullTextIndexMetadata();
        java.sql.PreparedStatement PS = Con.prepareStatement(Q);
        try
          {
            PS.setString(1, IX._Parent._ParentSchema._Name.toLowerCase(java.util.Locale.ROOT));
            PS.setString(2, IX._Parent._Name.toLowerCase(java.util.Locale.ROOT));
            PS.setString(3, IX.getFullTextDetails("postgres")._TsvectorColumn);
            java.sql.ResultSet RS = PS.executeQuery();
            try
              {
                while (RS.next() == true)
                  {
                    metadata._ArtifactExists = true;
                    metadata._ColumnType = RS.getString("column_type");
                    metadata._Generated = RS.getString("generated_kind");
                    metadata._Expression = RS.getString("generated_expression");
                    String indexName = RS.getString("index_name");
                    if (indexName != null)
                      {
                        FullTextPhysicalIndex index = new FullTextPhysicalIndex();
                        index._Name = indexName;
                        index._Method = RS.getString("access_method");
                        index._KeyCount = RS.getInt("key_count");
                        index._ColumnCount = RS.getInt("column_count");
                        index._FirstKeyIsArtifact = RS.getBoolean("first_key_is_artifact");
                        index._Valid = RS.getBoolean("index_valid");
                        index._Ready = RS.getBoolean("index_ready");
                        metadata._Indexes.add(index);
                      }
                  }
              }
            finally
              {
                RS.close();
              }
          }
        finally
          {
            PS.close();
          }
        return metadata;
      }

    private static String normalizeFullTextExpression(String expression)
      {
        if (expression == null)
          return "";
        StringBuilder normalized = new StringBuilder(expression.length());
        java.util.regex.Matcher textCast = Pattern.compile("(?i)::(?:text|varchar|character\\s+varying)(?![a-z0-9_$])").matcher(expression);
        boolean inString = false;
        boolean inIdentifier = false;
        for (int i = 0; i < expression.length(); ++i)
          {
            char c = expression.charAt(i);
            if (inString == true)
              {
                normalized.append(c);
                if (c == '\'' && i + 1 < expression.length() && expression.charAt(i + 1) == '\'')
                  normalized.append(expression.charAt(++i));
                else if (c == '\'')
                  inString = false;
              }
            else if (inIdentifier == true)
              {
                normalized.append(c);
                if (c == '"' && i + 1 < expression.length() && expression.charAt(i + 1) == '"')
                  normalized.append(expression.charAt(++i));
                else if (c == '"')
                  inIdentifier = false;
              }
            else if (c == '\'')
              {
                inString = true;
                normalized.append(c);
              }
            else if (c == '"')
              {
                inIdentifier = true;
                normalized.append(c);
              }
            else if (c == ':' && textCast.region(i, expression.length()).lookingAt() == true)
              {
                int end = textCast.end();
                int next = end;
                while (next < expression.length() && Character.isWhitespace(expression.charAt(next)) == true)
                  ++next;
                if (next == expression.length() || expression.charAt(next) != '(')
                  i = end - 1;
                else
                  normalized.append(c);
              }
            else if (Character.isWhitespace(c) == false && c != '(' && c != ')')
              normalized.append(Character.toLowerCase(c));
          }
        return normalized.toString();
      }

    @Override
    public String alterTableAddIndexDDL(Index IX)
    throws Exception
      {
        if (IX.isFullTextIndex() == false)
          return super.alterTableAddIndexDDL(IX);
        return "CREATE INDEX IF NOT EXISTS " + IX.getName() + " ON " + IX._Parent.getShortName() + " USING GIN (\""
        + IX.getFullTextDetails("postgres")._TsvectorColumn.replace("\"", "\"\"") + "\");\n";
      }

    @Override
    public boolean alterTableAddIndex(Connection Con, Index IX)
    throws Exception
      {
        if (IX.isFullTextIndex() == false)
          return super.alterTableAddIndex(Con, IX);
        String addColumn = "ALTER TABLE " + IX._Parent.getShortName() + " ADD COLUMN IF NOT EXISTS " + getFullTextColumnDefinition(IX) + ";";
        if (Con.executeDDL(IX._Parent._ParentSchema._Name, IX._Parent.getBaseName(), addColumn) == false)
          return false;
        return super.alterTableAddIndex(Con, IX);
      }

    @Override
    public String alterTableAddIndexUsingDDL(Index IX)
    throws Exception
      {
        boolean gin = true;
        Column vectorColumn = null;
        for (Column C : IX._ColumnObjs)
          {
            if (C.getType() != ColumnType.JSON && (C.getType() != ColumnType.STRING || C.isCollection() == false))
              gin = false;
            if (C.getType() == ColumnType.VECTOR)
              vectorColumn = C;
          }
        for (OrderBy OB : IX._OrderByObjs)
          if (OB._Col.getType() != ColumnType.JSON && (OB._Col.getType() != ColumnType.STRING || OB._Col.isCollection() == false))
            gin = false;
        if (gin == true && IX._Unique == true)
          throw new Exception(IX._Parent.getFullName() + " is defining index '" + IX.getName() + "' which is GIN-Elligible and also defined as UNIQUE: GIN indices cannot be unique.");

        if (gin == true)
          return " USING gin";

        if (vectorColumn != null)
          {
            return " USING " + getVectorIndexConfiguration(IX)._Algorithm;
          }

        return null;
      }

    public String alterTableAddIndexWithDDL(Index IX)
    throws Exception
      {
        for (Column C : IX._ColumnObjs)
          {
            if (C.getType() == ColumnType.VECTOR)
              {
                VectorIndexConfiguration details = getVectorIndexConfiguration(IX);
                if ("ivfflat".equals(details._Algorithm) == true)
                  return " WITH (lists=" + getPositiveOption(IX, details, "lists", "1000") + ")";
                return " WITH (m=" + getPositiveOption(IX, details, "m", "16")
                + ", ef_construction=" + getPositiveOption(IX, details, "ef_construction", "200") + ")";
              }
          }

        return null;
      }

    @Override
    protected String getIndexColumnModifier(Index IX, Column C)
    throws Exception
      {
        if (C.getType() == ColumnType.VECTOR)
          return " " + getVectorOperatorClass(IX, C, getVectorIndexConfiguration(IX));
        return super.getIndexColumnModifier(IX, C);
      }

    private static VectorIndexConfiguration getVectorIndexConfiguration(Index IX)
    throws Exception
      {
        for (Column C : IX._ColumnObjs)
          if (C != null && C.getType() == ColumnType.VECTOR && TextUtil.isNullOrEmpty(IX._IndexColumnModifiers.get(C.getName())) == false)
            throw new Exception(IX._Parent.getFullName() + " index '" + IX.getName() + "' uses the retired vector column-modifier syntax. Move its settings into the index 'vector' object.");

        Index.Details selected = IX.getDetails(DBType.Postgres);

        VectorIndexConfiguration details = new VectorIndexConfiguration();
        String algorithm = IX._Vector == null ? null : IX._Vector._Algorithm;
        if (selected != null && TextUtil.isNullOrEmpty(selected._Algorithm) == false)
          {
            if (TextUtil.isNullOrEmpty(algorithm) == false)
              throw new Exception(IX._Parent.getFullName() + " index '" + IX.getName() + "' cannot specify both vector.algorithm and vector.details[].algorithm.");
            algorithm = selected._Algorithm;
          }
        details._Algorithm = algorithm;
        details._Options = selected == null ? null : selected._Options;
        details._Distance = IX._Vector == null || TextUtil.isNullOrEmpty(IX._Vector._Distance) == true ? "euclidean" : IX._Vector._Distance.toLowerCase();
        if (TextUtil.isNullOrEmpty(details._Algorithm) == true)
          details._Algorithm = "ivfflat";
        else
          details._Algorithm = details._Algorithm.toLowerCase();
        if ("ivf".equals(details._Algorithm) == true)
          details._Algorithm = "ivfflat";
        if ("ivfflat".equals(details._Algorithm) == false && "hnsw".equals(details._Algorithm) == false)
          throw new Exception(IX._Parent.getFullName() + " index '" + IX.getName() + "' has unsupported PostgreSQL vector algorithm '" + details._Algorithm + "'. Supported algorithms: ivf, hnsw.");

        if (TextUtil.isNullOrEmpty(details._Distance) == true)
          details._Distance = "euclidean";
        else
          details._Distance = details._Distance.toLowerCase();
        Column vectorColumn = null;
        for (Column C : IX._ColumnObjs)
          if (C != null && C.getType() == ColumnType.VECTOR)
            {
              vectorColumn = C;
              break;
            }
        getVectorOperatorClass(IX, vectorColumn, details);

        java.util.Map<String, String> options = new java.util.HashMap<String, String>();
        if (details._Options != null)
          for (Option option : details._Options)
            {
              if (option == null || TextUtil.isNullOrEmpty(option._Option) == true || TextUtil.isNullOrEmpty(option._Value) == true)
                throw new Exception(IX._Parent.getFullName() + " index '" + IX.getName() + "' has a vector option without both 'option' and 'value'.");
              if (options.put(option._Option.toLowerCase(), option._Value) != null)
                throw new Exception(IX._Parent.getFullName() + " index '" + IX.getName() + "' has duplicate vector option '" + option._Option + "'.");
            }
        if ("ivfflat".equals(details._Algorithm) == true)
          {
            for (String option : options.keySet())
              if ("lists".equals(option) == false)
                throw new Exception(IX._Parent.getFullName() + " index '" + IX.getName() + "' has unsupported ivfflat option '" + option + "'.");
          }
        else
          for (String option : options.keySet())
            if ("m".equals(option) == false && "ef_construction".equals(option) == false)
              throw new Exception(IX._Parent.getFullName() + " index '" + IX.getName() + "' has unsupported hnsw option '" + option + "'.");

        return details;
      }

    private static String getPositiveOption(Index IX, VectorIndexConfiguration details, String name, String defaultValue)
    throws Exception
      {
        if (details._Options != null)
          for (Option option : details._Options)
            if (name.equalsIgnoreCase(option._Option) == true)
              {
                try
                  {
                    int value = Integer.parseInt(option._Value);
                    if (value > 0)
                      return Integer.toString(value);
                  }
                catch (NumberFormatException ignored)
                  {
                  }
                throw new Exception(IX._Parent.getFullName() + " index '" + IX.getName() + "' has invalid positive integer vector option '" + name + "': '" + option._Value + "'.");
              }
        return defaultValue;
      }

    private static String getVectorOperatorClass(Index IX, Column vectorColumn, VectorIndexConfiguration details)
    throws Exception
      {
        String type = vectorColumn == null || TextUtil.isNullOrEmpty(vectorColumn.getTypeModifier()) == true ? "vector" : vectorColumn.getTypeModifier().toLowerCase();
        String distance = details._Distance;
        boolean hnsw = "hnsw".equals(details._Algorithm);

        if ("vector".equals(type) == true || "halfvec".equals(type) == true || "sparsevec".equals(type) == true)
          {
            if ("euclidean".equals(distance) == true)
              return type + "_l2_ops";
            if ("dot".equals(distance) == true)
              return type + "_ip_ops";
            if ("cosine".equals(distance) == true)
              return type + "_cosine_ops";
            if ("l1".equals(distance) == true && hnsw == true)
              return type + "_l1_ops";
          }
        else if ("bit".equals(type) == true)
          {
            if ("hamming".equals(distance) == true)
              return "bit_hamming_ops";
            if ("jaccard".equals(distance) == true && hnsw == true)
              return "bit_jaccard_ops";
          }

        String supported = "vector".equals(type) == true || "halfvec".equals(type) == true
        ? hnsw == true ? "euclidean, dot, cosine, l1" : "euclidean, dot, cosine"
        : "sparsevec".equals(type) == true ? "hnsw: euclidean, dot, cosine, l1"
        : "bit".equals(type) == true ? hnsw == true ? "hamming, jaccard" : "hamming"
        : "none";
        throw new Exception(IX._Parent.getFullName() + " index '" + IX.getName() + "' has unsupported PostgreSQL vector distance '" + distance + "' for type '" + type + "' and algorithm '" + details._Algorithm + "'. Supported distances: " + supported + ".");
      }

    private static class VectorIndexConfiguration
      {
        String _Distance;
        String _Algorithm;
        java.util.List<Option> _Options;
      }

  }
