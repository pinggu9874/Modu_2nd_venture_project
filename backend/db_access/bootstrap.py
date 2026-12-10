"""Explicit new-database role provisioning. Never transfers existing table owners."""
import os,sys
import psycopg
from psycopg import sql
from .policy import role_names,check_role,PolicyError


def provision(connection):
    manager,runtime=role_names()
    passwords=[os.environ.get(k,'') for k in ('POSTGRES_PASSWORD','POSTGRES_MANAGER_PASSWORD','POSTGRES_RUNTIME_PASSWORD')]
    if len(set(passwords))!=3 or any(len(p)<32 or p.startswith('GENERATE_') for p in passwords):
        raise PolicyError('three_distinct_private_passwords_required')
    with connection.transaction(),connection.cursor() as c:
        c.execute('SELECT current_user,current_database()');admin,database=c.fetchone()
        if admin in (manager,runtime):raise PolicyError('separate_bootstrap_account_required')
        c.execute("SELECT pg_get_userbyid(c.relowner) FROM pg_class c JOIN pg_namespace n ON n.oid=c.relnamespace WHERE n.nspname='public' AND c.relkind IN ('r','p','v','m','f')")
        if any(r[0]!=manager for r in c.fetchall()):raise PolicyError('existing_owner_mismatch_no_automatic_transfer')
        for name,key in [(manager,'POSTGRES_MANAGER_PASSWORD'),(runtime,'POSTGRES_RUNTIME_PASSWORD')]:
            password=os.environ.get(key,'')
            if len(password)<32 or password.startswith('GENERATE_'):raise PolicyError('private_role_password_required')
            c.execute('SELECT 1 FROM pg_roles WHERE rolname=%s',[name])
            if not c.fetchone():
                c.execute(sql.SQL('CREATE ROLE {} LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE NOREPLICATION NOBYPASSRLS NOINHERIT PASSWORD {}').format(sql.Identifier(name),sql.Literal(password)))
            check_role(c,name)  # Reruns never reset passwords or silently demote roles.
        c.execute(sql.SQL('REVOKE ALL ON DATABASE {} FROM PUBLIC, {}').format(sql.Identifier(database),sql.Identifier(runtime)))
        c.execute(sql.SQL('GRANT CONNECT ON DATABASE {} TO {}, {}').format(sql.Identifier(database),sql.Identifier(manager),sql.Identifier(runtime)))
        c.execute(sql.SQL('REVOKE ALL ON SCHEMA public FROM PUBLIC, {}').format(sql.Identifier(runtime)))
        c.execute(sql.SQL('GRANT USAGE,CREATE ON SCHEMA public TO {}').format(sql.Identifier(manager)))
        c.execute(sql.SQL('GRANT USAGE ON SCHEMA public TO {}').format(sql.Identifier(runtime)))


def main():
    if sys.argv[1:]!=['--apply']:raise PolicyError('explicit_apply_required')
    with psycopg.connect(dbname=os.environ['POSTGRES_DB'],user=os.environ['POSTGRES_USER'],password=os.environ['POSTGRES_PASSWORD'],host=os.environ.get('POSTGRES_HOST','db'),connect_timeout=5) as conn:
        provision(conn)
    print('DB roles provisioned; existing records and existing role passwords preserved.')


if __name__=='__main__':
    try:main()
    except Exception as exc:
        print('Role provisioning failed: '+(str(exc) if isinstance(exc,PolicyError) else type(exc).__name__),file=sys.stderr)
        raise SystemExit(1)
