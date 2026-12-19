"""Restricted mysqldump-to-clone transformation; never a general SQL rewriter.

Data INSERT bytes are preserved. Only schema-selection identifiers and foreign
key declarations are moved. FKs are added after data with checks ON, so cyclic
relations are validated rather than imported with FOREIGN_KEY_CHECKS=0.
"""
import re
from .session_policy import require

TARGETS = {'thesis_web':'thesis_web_aiu07_rehearsal', 'thesis_ai':'thesis_ai_aiu07_rehearsal'}
IDENT = r'[A-Za-z_][A-Za-z0-9_]{0,63}'


def rewrite_dump(raw):
    require(type(raw) is bytes and 0 < len(raw) <= 512*1024**2, 'CLONE_DUMP_SIZE_INVALID')
    return b''.join(rewrite_lines(raw.splitlines(keepends=True)))


def rewrite_lines(lines):
    """One bounded SQL line at a time; retain only bounded DDL/FK metadata.

    Callers exhaust this generator once for validation before any restore, then
    rerun it over the sealed encrypted archive. It never executes SQL itself.
    """
    yield b'SET SESSION FOREIGN_KEY_CHECKS=1;\nSET SESSION UNIQUE_CHECKS=1;\n'
    foreign = []
    seen = set()
    schema = None
    table = None
    block = []
    tables = set()
    ddl_bytes=foreign_bytes=0
    for ordinal,raw in enumerate(lines):
        require(type(raw) is bytes and len(raw)<=16*1024**2+1,'CLONE_SQL_LINE_BOUND')
        line=raw.decode('utf-8-sig' if ordinal==0 else 'utf-8',errors='strict').rstrip('\r\n')
        if not line.strip() or line.startswith('--'):
            continue
        if table is not None:
            if line.lstrip().startswith('CONSTRAINT ') and ' FOREIGN KEY ' in line:
                # SHOW CREATE/mysqldump emits one FK per line. Unexpected
                # expressions/identifiers stop the import instead of guessing.
                fk = line.strip().removesuffix(',')
                pattern = (rf'CONSTRAINT `{IDENT}` FOREIGN KEY \(`{IDENT}`(?:, ?`{IDENT}`)*\) '
                           rf'REFERENCES (?:`({IDENT})`\.)?`{IDENT}` \(`{IDENT}`(?:, ?`{IDENT}`)*\)'
                           r'(?: ON (?:DELETE|UPDATE) (?:RESTRICT|CASCADE|SET NULL|NO ACTION))*')
                match = re.fullmatch(pattern,fk)
                require(match is not None, 'CLONE_FOREIGN_KEY_FORMAT_UNSUPPORTED')
                if match.group(1):
                    require(match.group(1) in TARGETS, 'CLONE_FOREIGN_KEY_OUTSIDE_SCOPE')
                    fk = fk.replace('REFERENCES `'+match.group(1)+'`.', 'REFERENCES `'+TARGETS[match.group(1)]+'`.',1)
                foreign.append(f'USE `{TARGETS[schema]}`;\nALTER TABLE `{table}` ADD {fk};')
                foreign_bytes+=len(raw)
                require(foreign_bytes<=1024**2,'CLONE_FOREIGN_KEY_METADATA_BOUND')
            elif line.startswith(') ENGINE=InnoDB') and line.endswith(';'):
                if block[-1].endswith(','):
                    block[-1] = block[-1][:-1]
                for statement in block+[line]:yield (statement+'\n').encode('utf-8')
                table = None
                block = []
                ddl_bytes=0
            else:
                require(not line.startswith(('CREATE ','USE ','DROP ','INSERT ','DELIMITER')),
                        'CLONE_CREATE_BLOCK_INVALID')
                block.append(line)
                ddl_bytes+=len(raw)
                require(ddl_bytes<=1024**2,'CLONE_TABLE_DDL_BOUND')
            continue
        create = re.fullmatch(r'CREATE DATABASE\s+(?:/\*!\d+\s+IF NOT EXISTS\s*\*/\s*)?`('+IDENT+r')`([^;]*);',line)
        if create:
            source = create.group(1)
            require(source in TARGETS and source not in seen,'CLONE_DATABASE_SCOPE_INVALID')
            seen.add(source)
            yield ('CREATE DATABASE `'+TARGETS[source]+'`'+create.group(2)+';\n').encode()
            continue
        use = re.fullmatch(r'USE `('+IDENT+r')`;',line)
        if use:
            schema = use.group(1)
            require(schema in seen, 'CLONE_DATABASE_SCOPE_INVALID')
            yield ('USE `'+TARGETS[schema]+'`;\n').encode()
            continue
        create_table = re.fullmatch(r'CREATE TABLE `('+IDENT+r')` \(',line)
        if create_table:
            require(schema in seen and (schema,create_table.group(1)) not in tables, 'CLONE_TABLE_SCOPE_INVALID')
            table = create_table.group(1)
            tables.add((schema,table))
            require(len(tables)<=4096,'CLONE_TABLE_COUNT_BOUND')
            block = [line]
            continue
        insert = re.match(r'INSERT INTO `('+IDENT+r')`(?: \(| VALUES )',line)
        if insert:
            require((schema,insert.group(1)) in tables and line.endswith(';'), 'CLONE_INSERT_SCOPE_INVALID')
            yield (line+'\n').encode('utf-8')  # No replacement inside data values.
            continue
        if re.fullmatch(r'/\*!\d+ SET .* \*/;',line):
            if 'FOREIGN_KEY_CHECKS' in line or 'UNIQUE_CHECKS' in line:
                continue
            require('GLOBAL' not in line and 'SQL_LOG_BIN' not in line, 'CLONE_GLOBAL_SETTING_FORBIDDEN')
            if 'SQL_MODE=' in line and 'NO_AUTO_VALUE_ON_ZERO' in line:
                yield b"SET @OLD_SQL_MODE=@@SQL_MODE, SQL_MODE=CONCAT(@@SQL_MODE,',NO_AUTO_VALUE_ON_ZERO');\n"
            else:
                yield (line+'\n').encode('utf-8')
            continue
        raise ValueError('CLONE_SQL_STATEMENT_UNSUPPORTED')
    require(table is None and seen == set(TARGETS) and all(any(s==source for s,t in tables) for source in TARGETS),
            'CLONE_DUMP_INCOMPLETE')
    for statement in foreign:yield (statement+'\n').encode('utf-8')
    yield b'SET SESSION FOREIGN_KEY_CHECKS=1;\n'
