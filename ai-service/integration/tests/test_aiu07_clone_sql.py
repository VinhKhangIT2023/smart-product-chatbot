"""DDL remapping fixtures; no mysql invocation, schema creation or real backup."""
import os
import unittest
from aiu07.clone_sql import rewrite_dump
from aiu07.private_backup import crypt


def fixture():
    return b'''/*!40014 SET @OLD_FOREIGN_KEY_CHECKS=@@FOREIGN_KEY_CHECKS, FOREIGN_KEY_CHECKS=0 */;
/*!40101 SET @OLD_SQL_MODE=@@SQL_MODE, SQL_MODE='NO_AUTO_VALUE_ON_ZERO' */;
CREATE DATABASE /*!32312 IF NOT EXISTS*/ `thesis_web` /*!40100 DEFAULT CHARACTER SET utf8mb4 */;
USE `thesis_web`;
CREATE TABLE `accounts` (
  `id` bigint NOT NULL,
  `note` varchar(200) DEFAULT NULL,
  PRIMARY KEY (`id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
INSERT INTO `accounts` VALUES (1,'thesis_web and USE `thesis_ai`; are literal data');
CREATE TABLE `orders` (
  `id` bigint NOT NULL,
  `account_id` bigint NOT NULL,
  PRIMARY KEY (`id`),
  CONSTRAINT `fk_account` FOREIGN KEY (`account_id`) REFERENCES `thesis_web`.`accounts` (`id`) ON DELETE RESTRICT
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
INSERT INTO `orders` VALUES (1,1);
CREATE DATABASE /*!32312 IF NOT EXISTS*/ `thesis_ai` /*!40100 DEFAULT CHARACTER SET utf8mb4 */;
USE `thesis_ai`;
CREATE TABLE `control` (
  `id` int NOT NULL,
  PRIMARY KEY (`id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
INSERT INTO `control` VALUES (1);
/*!40014 SET FOREIGN_KEY_CHECKS=@OLD_FOREIGN_KEY_CHECKS */;
'''


class CloneSqlTests(unittest.TestCase):
    def test_only_identifiers_move_values_stay_exact_and_fk_is_validated_last(self):
        result=rewrite_dump(fixture()).decode()
        self.assertIn('CREATE DATABASE `thesis_web_aiu07_rehearsal`',result)
        self.assertNotIn('IF NOT EXISTS',result)
        self.assertNotIn('FOREIGN_KEY_CHECKS=0',result)
        self.assertIn("'thesis_web and USE `thesis_ai`; are literal data'",result)
        self.assertGreater(result.index('ALTER TABLE `orders` ADD CONSTRAINT'),result.index('INSERT INTO `control`'))
        self.assertIn('REFERENCES `thesis_web_aiu07_rehearsal`.`accounts`',result)
        self.assertIn("SQL_MODE=CONCAT(@@SQL_MODE,',NO_AUTO_VALUE_ON_ZERO')",result)

    def test_unknown_source_drop_or_partial_dump_is_rejected(self):
        for raw in (fixture().replace(b'CREATE DATABASE /*!32312 IF NOT EXISTS*/ `thesis_ai`',b'CREATE DATABASE `other`'),
                    fixture()+b'DROP DATABASE `thesis_web`;\n',
                    fixture().replace(b'REFERENCES `thesis_web`.',b'REFERENCES `outside`.'),
                    fixture()[:fixture().index(b'CREATE DATABASE /*!32312 IF NOT EXISTS*/ `thesis_ai`')]):
            with self.subTest(raw_length=len(raw)),self.assertRaises((ValueError,RuntimeError)):
                rewrite_dump(raw)

    def test_global_settings_triggers_or_unexpected_create_blocks_refused(self):
        for line in (b'SET GLOBAL general_log=1;\n',b'DELIMITER ;;\n',b'/*!50003 CREATE TRIGGER x */;\n'):
            with self.assertRaises((ValueError,RuntimeError)):rewrite_dump(fixture()+line)

    @unittest.skipUnless(os.name=='nt','Windows DPAPI only')
    def test_dpapi_roundtrip_and_tamper_fails_without_any_real_backup(self):
        plain=b'AIU07 FIXTURE ONLY no customer data\x00\xff'
        protected=crypt(plain)
        self.assertNotIn(plain,protected)
        self.assertEqual(crypt(protected,decrypt=True),plain)
        with self.assertRaises(OSError):crypt(protected[:-12]+b'tampered-end',decrypt=True)


if __name__=='__main__':unittest.main()
