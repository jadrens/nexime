CREATE TABLE exact_entries (
    py TEXT NOT NULL,
    word TEXT NOT NULL,
    boost REAL NOT NULL,
    syls TEXT NOT NULL,
    src TEXT NOT NULL,
    PRIMARY KEY (py, word)
) WITHOUT ROWID;
CREATE TABLE jianpin_entries (
    jp TEXT NOT NULL,
    word TEXT NOT NULL,
    boost REAL NOT NULL,
    syls TEXT NOT NULL,
    src TEXT NOT NULL,
    PRIMARY KEY (jp, word)
) WITHOUT ROWID;
CREATE TABLE fuzzy_entries (
    fkey TEXT NOT NULL,
    word TEXT NOT NULL,
    boost REAL NOT NULL,
    syls TEXT NOT NULL,
    src TEXT NOT NULL,
    PRIMARY KEY (fkey, word)
) WITHOUT ROWID;
CREATE TABLE char_pinyin (
    ch TEXT PRIMARY KEY,
    readings TEXT NOT NULL
) WITHOUT ROWID;

INSERT INTO exact_entries VALUES ('limancaixiang', '黎曼猜想', 1.881, 'li man cai xiang', 'zhwiki');
INSERT INTO exact_entries VALUES ('liman', '李曼', 2.098, 'li man', 'thuocl');
INSERT INTO exact_entries VALUES ('caixiang', '猜想', 1.99, 'cai xiang', 'zhwiki');
INSERT INTO exact_entries VALUES ('caixiang', '才像', 1.315, 'cai xiang', 'rime_ice');
INSERT INTO exact_entries VALUES ('shizui', '是最', 1.367, 'shi zui', 'rime_ice');
INSERT INTO exact_entries VALUES ('kexuede', '科学的', 0.95, 'ke xue de', 'rime_ice');
INSERT INTO exact_entries VALUES ('kexue', '科学', 2.72, 'ke xue', 'moegirl');

INSERT INTO fuzzy_entries VALUES ('limancaixian', '黎曼猜想', 1.881, 'li man cai xiang', 'zhwiki');
INSERT INTO fuzzy_entries VALUES ('sizui', '是最', 1.367, 'shi zui', 'rime_ice');

INSERT INTO char_pinyin VALUES ('黎', 'li');
INSERT INTO char_pinyin VALUES ('曼', 'man');
INSERT INTO char_pinyin VALUES ('猜', 'cai');
INSERT INTO char_pinyin VALUES ('想', 'xiang');
INSERT INTO char_pinyin VALUES ('是', 'shi');
INSERT INTO char_pinyin VALUES ('最', 'zui');
INSERT INTO char_pinyin VALUES ('科', 'ke');
INSERT INTO char_pinyin VALUES ('学', 'xue');
INSERT INTO char_pinyin VALUES ('的', 'de');
INSERT INTO char_pinyin VALUES ('粒', 'li');
INSERT INTO char_pinyin VALUES ('慢', 'man');
INSERT INTO char_pinyin VALUES ('棉', 'mian');
INSERT INTO char_pinyin VALUES ('才', 'cai');
INSERT INTO char_pinyin VALUES ('像', 'xiang');
INSERT INTO jianpin_entries VALUES ('lm', '李曼', 2.098, 'li man', 'thuocl');
