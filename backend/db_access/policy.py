"""Explicit allowlist. No row updates, table transfers, or implicit new-table grants."""
import os
import re
from psycopg import sql

HISTORY = frozenset({
    'fieldwork_workreceipt', 'fieldwork_studentsample',
    'fieldops_offlinecutoff', 'fieldops_offlinerecord', 'fieldops_fieldpacket', 'fieldops_fieldaction', 'fieldops_channelbinding',
    'observations_mediachunk',
    'observations_observation', 'observations_reconciliationreceipt', 'observations_devicecommandreceipt',
    'gatherings_rosterchange', 'gatherings_receipt', 'enrollment_enrollmentreceipt',
    'operations_sosaudit', 'operations_safetyaction', 'operations_operationreceipt', 'risk_reviews_riskresult',
    'risk_reviews_evidence', 'risk_reviews_teacherreview', 'risk_reviews_reviewreceipt', 'risk_reviews_adapterrun',
})
MUTABLE = frozenset({
    'fieldwork_workitem', 'fieldwork_studentshare',
    'fieldops_fieldstate', 'fieldops_capturesession', 'fieldops_storageusage',
    'observations_event', 'observations_source', 'observations_devicecredential',
    'gatherings_membership', 'gatherings_eventstate', 'gatherings_round', 'gatherings_target',
    'enrollment_invitation', 'operations_participantsourcelink', 'operations_safetycase',
})
READ_ONLY = frozenset({'auth_group', 'auth_permission', 'auth_group_permissions', 'auth_user_groups',
                       'auth_user_user_permissions', 'django_content_type', 'django_migrations'})
TABLES = HISTORY | MUTABLE | READ_ONLY | {'auth_user', 'django_session'}
FUNCTION_BODY = "BEGIN RAISE EXCEPTION 'History is append-only' USING ERRCODE = '42501'; END;"
ROW_TRIGGER = 'safety_history_no_change'
TRUNCATE_TRIGGER = 'safety_history_no_truncate'
FUNCTION = 'safety_reject_history_mutation'


class PolicyError(Exception):
    """Contains safe diagnostic codes only, not credentials or row content."""


def role_names():
    manager = os.environ.get('POSTGRES_MANAGER_USER', '')
    runtime = os.environ.get('POSTGRES_RUNTIME_USER', '')
    if (manager == runtime or not all(re.fullmatch(r'[a-z][a-z0-9_]{0,62}', n) for n in (manager, runtime))):
        raise PolicyError('distinct_valid_role_names_required')
    return manager, runtime


def check_role(cursor, name):
    cursor.execute('SELECT oid,rolsuper,rolcreatedb,rolcreaterole,rolreplication,rolbypassrls,rolinherit,rolcanlogin FROM pg_roles WHERE rolname=%s', [name])
    row = cursor.fetchone()
    if row is None or any(row[1:7]) or not row[7]:
        raise PolicyError('unsafe_or_missing_role')
    cursor.execute('SELECT 1 FROM pg_auth_members WHERE member=%s LIMIT 1', [row[0]])
    if cursor.fetchone():
        raise PolicyError('role_membership_not_allowed')
    return row[0]


def relation_inventory(cursor):
    cursor.execute("SELECT c.relname,pg_get_userbyid(c.relowner),c.oid,c.relkind FROM pg_class c JOIN pg_namespace n ON n.oid=c.relnamespace WHERE n.nspname='public' AND c.relkind IN ('r','p','v','m','f') ORDER BY c.relname")
    rows = cursor.fetchall()
    if {r[0] for r in rows} != TABLES or any(r[3] != 'r' for r in rows):
        raise PolicyError('schema_allowlist_mismatch')
    return rows


def expected_table_privileges(table):
    if table in HISTORY: return {'SELECT', 'INSERT'}
    if table in MUTABLE: return {'SELECT', 'INSERT', 'UPDATE'}
    if table == 'django_session': return {'SELECT', 'INSERT', 'UPDATE', 'DELETE'}
    return {'SELECT'}


def special_update_columns(table):
    # PostgreSQL row locks require UPDATE on at least one column. The trigger
    # rejects even no-op changes to this column; the grant is only for locking.
    if table == 'risk_reviews_riskresult': return {'id'}
    if table == 'auth_user': return {'last_login'}
    return set()


def apply(cursor):
    """Called as the non-superuser migration owner, inside one transaction."""
    manager, runtime = role_names()
    cursor.execute('SELECT current_user,session_user')
    if cursor.fetchone() != (manager, manager): raise PolicyError('manager_connection_required')
    check_role(cursor, manager);check_role(cursor, runtime)
    relations = relation_inventory(cursor)
    if any(owner != manager for _, owner, _, _ in relations):
        raise PolicyError('existing_owner_mismatch_no_automatic_transfer')
    for kind in ('TABLES', 'SEQUENCES', 'FUNCTIONS'):
        for scope in ('', ' IN SCHEMA public'):
            cursor.execute(sql.SQL('ALTER DEFAULT PRIVILEGES{} REVOKE ALL ON {} FROM {}, PUBLIC').format(
                sql.SQL(scope), sql.SQL(kind), sql.Identifier(runtime)))
    cursor.execute(sql.SQL('CREATE OR REPLACE FUNCTION public.{}() RETURNS trigger LANGUAGE plpgsql SECURITY INVOKER SET search_path=pg_catalog AS {}').format(sql.Identifier(FUNCTION), sql.Literal(FUNCTION_BODY)))
    cursor.execute(sql.SQL('REVOKE ALL ON FUNCTION public.{}() FROM PUBLIC, {}').format(sql.Identifier(FUNCTION), sql.Identifier(runtime)))
    for table, _, oid, _ in relations:
        qualified = sql.Identifier('public', table)
        cursor.execute(sql.SQL('REVOKE ALL ON TABLE {} FROM {}, PUBLIC').format(qualified, sql.Identifier(runtime)))
        cursor.execute('SELECT attname FROM pg_attribute WHERE attrelid=%s AND attnum>0 AND NOT attisdropped ORDER BY attnum', [oid])
        columns = [r[0] for r in cursor.fetchall()]
        cursor.execute(sql.SQL('REVOKE ALL PRIVILEGES ({}) ON TABLE {} FROM {}, PUBLIC').format(
            sql.SQL(',').join(map(sql.Identifier, columns)), qualified, sql.Identifier(runtime)))
        cursor.execute(sql.SQL('GRANT {} ON TABLE {} TO {}').format(
            sql.SQL(',').join(map(sql.SQL, sorted(expected_table_privileges(table)))), qualified, sql.Identifier(runtime)))
        for column in special_update_columns(table):
            cursor.execute(sql.SQL('GRANT UPDATE ({}) ON TABLE {} TO {}').format(sql.Identifier(column), qualified, sql.Identifier(runtime)))
        for column in columns:
            cursor.execute('SELECT pg_get_serial_sequence(%s,%s)', ['public.'+table,column])
            sequence = cursor.fetchone()[0]
            if sequence:
                schema, name = sequence.split('.',1)
                seq = sql.Identifier(schema.strip('"'), name.strip('"'))
                cursor.execute(sql.SQL('REVOKE ALL ON SEQUENCE {} FROM {}, PUBLIC').format(seq, sql.Identifier(runtime)))
                if table in HISTORY | MUTABLE:
                    cursor.execute(sql.SQL('GRANT USAGE ON SEQUENCE {} TO {}').format(seq,sql.Identifier(runtime)))
        if table in HISTORY:
            for trigger, clause in [(ROW_TRIGGER,'BEFORE UPDATE OR DELETE'), (TRUNCATE_TRIGGER,'BEFORE TRUNCATE')]:
                cursor.execute(sql.SQL('DROP TRIGGER IF EXISTS {} ON {}').format(sql.Identifier(trigger),qualified))
                cursor.execute(sql.SQL('CREATE TRIGGER {} {} ON {} FOR EACH {} EXECUTE FUNCTION public.{}()').format(
                    sql.Identifier(trigger),sql.SQL(clause),qualified,sql.SQL('ROW' if trigger==ROW_TRIGGER else 'STATEMENT'),sql.Identifier(FUNCTION)))
    verify(cursor, require_runtime=False)


def verify(cursor, require_runtime=True):
    """Read-only startup/manual check, including PUBLIC and column grants."""
    manager, runtime = role_names()
    cursor.execute('SELECT current_user,session_user,current_database()')
    current, session, database = cursor.fetchone()
    if require_runtime and (current != runtime or session != runtime): raise PolicyError('direct_runtime_login_required')
    runtime_oid=check_role(cursor, runtime);manager_oid=check_role(cursor, manager)
    cursor.execute("SELECT 1 FROM pg_database WHERE datname=current_database() AND datdba=%s UNION ALL SELECT 1 FROM pg_namespace WHERE nspowner=%s LIMIT 1", [runtime_oid,runtime_oid])
    if cursor.fetchone(): raise PolicyError('runtime_database_or_schema_owner')
    cursor.execute("SELECT has_parameter_privilege(%s,'session_replication_role','SET'),has_parameter_privilege(%s,'session_replication_role','ALTER SYSTEM'),current_setting('session_replication_role')", [runtime,runtime])
    can_set,can_alter,replication_role=cursor.fetchone()
    if can_set or can_alter or replication_role!='origin': raise PolicyError('trigger_bypass_configuration')
    cursor.execute("SELECT 1 FROM pg_default_acl d CROSS JOIN LATERAL aclexplode(d.defaclacl) a WHERE d.defaclrole=%s AND d.defaclobjtype IN ('r','S','f') AND a.grantee IN (0,%s) LIMIT 1", [manager_oid,runtime_oid])
    if cursor.fetchone(): raise PolicyError('unsafe_default_privileges')
    cursor.execute("SELECT 1 FROM pg_default_acl WHERE defaclrole=%s AND defaclnamespace=0 AND defaclobjtype='f'", [manager_oid])
    if not cursor.fetchone(): raise PolicyError('function_default_policy_missing')
    relations = relation_inventory(cursor)
    if any(owner != manager for _,owner,_,_ in relations): raise PolicyError('table_owner_mismatch')
    cursor.execute("SELECT has_database_privilege(%s,%s,'CREATE'),has_database_privilege(%s,%s,'TEMP'),has_schema_privilege(%s,'public','CREATE')", [runtime,database,runtime,database,runtime])
    if any(cursor.fetchone()): raise PolicyError('runtime_ddl_or_temp_privilege')
    cursor.execute("SELECT nspname FROM pg_namespace WHERE nspname !~ '^pg_' AND nspname <> 'information_schema' AND has_schema_privilege(%s,oid,'CREATE')", [runtime])
    if cursor.fetchone(): raise PolicyError('writable_schema')
    cursor.execute("SELECT 1 FROM pg_proc p JOIN pg_namespace n ON n.oid=p.pronamespace WHERE n.nspname !~ '^pg_' AND p.prosecdef AND has_function_privilege(%s,p.oid,'EXECUTE') LIMIT 1", [runtime])
    if cursor.fetchone(): raise PolicyError('accessible_security_definer')
    # Ask this server which table privileges it supports. PostgreSQL 16 rejects
    # the name MAINTAIN; servers that implement it must still verify it is denied.
    cursor.execute("SELECT DISTINCT privilege_type FROM aclexplode(acldefault('r', current_user::regrole::oid))")
    privileges = tuple(sorted(row[0] for row in cursor.fetchall()))
    if not {'SELECT','INSERT','UPDATE','DELETE','TRUNCATE','REFERENCES','TRIGGER'}.issubset(privileges):
        raise PolicyError('unexpected_table_privilege_catalog')
    for table,_,oid,_ in relations:
        expected = expected_table_privileges(table)
        cursor.execute("SELECT p,has_table_privilege(%s,%s::oid,p),has_table_privilege(%s,%s::oid,p||' WITH GRANT OPTION') FROM unnest(%s::text[]) p", [runtime,oid,runtime,oid,list(privileges)])
        for privilege,allowed,grantable in cursor.fetchall():
            if allowed != (privilege in expected) or grantable: raise PolicyError('table_acl_mismatch:'+table)
        cursor.execute("SELECT a.attname,p,has_column_privilege(%s,a.attrelid,a.attnum,p),has_column_privilege(%s,a.attrelid,a.attnum,p||' WITH GRANT OPTION') FROM pg_attribute a CROSS JOIN unnest(%s::text[]) p WHERE a.attrelid=%s::oid AND a.attnum>0 AND NOT a.attisdropped", [runtime,runtime,['SELECT','INSERT','UPDATE','REFERENCES'],oid])
        for name,privilege,allowed,grantable in cursor.fetchall():
            wanted = privilege in expected or (privilege=='UPDATE' and name in special_update_columns(table))
            if allowed != wanted or grantable: raise PolicyError('column_acl_mismatch:'+table)
        if table in HISTORY:
            cursor.execute('SELECT tgname,tgenabled,tgtype,p.proname,p.prosrc,p.prosecdef,pg_get_userbyid(p.proowner),p.proconfig,t.tgqual,t.tgattr::text,t.tgnargs FROM pg_trigger t JOIN pg_proc p ON p.oid=t.tgfoid WHERE tgrelid=%s AND tgname IN (%s,%s)', [oid,ROW_TRIGGER,TRUNCATE_TRIGGER])
            guards = {r[0]:r for r in cursor.fetchall()}
            for name, tgtype in [(ROW_TRIGGER,27),(TRUNCATE_TRIGGER,34)]:
                r=guards.get(name)
                if not r or r[1]!='O' or r[2]!=tgtype or r[3]!=FUNCTION or r[4]!=FUNCTION_BODY or r[5] or r[6]!=manager or r[7]!=['search_path=pg_catalog'] or r[8] is not None or r[9]!='' or r[10]!=0:
                    raise PolicyError('history_trigger_mismatch:'+table)
    cursor.execute("SELECT c.oid,c.relname,pg_get_userbyid(c.relowner),parent.relname FROM pg_class c JOIN pg_namespace n ON n.oid=c.relnamespace LEFT JOIN pg_depend d ON d.objid=c.oid AND d.classid='pg_class'::regclass AND d.refclassid='pg_class'::regclass AND d.deptype IN ('a','i') LEFT JOIN pg_class parent ON parent.oid=d.refobjid WHERE n.nspname='public' AND c.relkind='S'")
    sequences = cursor.fetchall()
    for oid,name,owner,parent in sequences:
        if owner!=manager: raise PolicyError('sequence_owner_mismatch')
        cursor.execute("SELECT p,has_sequence_privilege(%s,%s::oid,p),has_sequence_privilege(%s,%s::oid,p||' WITH GRANT OPTION') FROM unnest(%s::text[]) p",[runtime,oid,runtime,oid,['USAGE','SELECT','UPDATE']])
        for privilege,allowed,grantable in cursor.fetchall():
            if allowed != (privilege=='USAGE' and parent in HISTORY|MUTABLE) or grantable: raise PolicyError('sequence_acl_mismatch')
    return {'policy':'db-roles-v050','tables':len(TABLES),'append_only_tables':len(HISTORY),'runtime_verified':require_runtime}
