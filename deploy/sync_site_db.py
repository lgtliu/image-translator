"""把宝塔站点库里的 SSL 状态同步为已启用，并清理多余域名别名。
在服务器上执行：python3 /root/backup-20261128/sync_site_db.py
"""
import json
import sqlite3

DB = '/www/server/panel/data/db/site.db'
SITE_ID = 2
KEEP = {'39.107.28.88', 'www.taolu.xin', 'taolu.xin'}

conn = sqlite3.connect(DB)
row = conn.execute('select project_config from sites where id = ?', (SITE_ID,)).fetchone()
cfg = json.loads(row[0])
ssl = cfg.setdefault('ssl_info', {})
ssl['ssl_status'] = True
ssl['force_https'] = True
conn.execute('update sites set project_config = ? where id = ?', (json.dumps(cfg), SITE_ID))

for name, in conn.execute('select name from domain where pid = ?', (SITE_ID,)).fetchall():
    if name not in KEEP:
        conn.execute('delete from domain where pid = ? and name = ?', (SITE_ID, name))
        print('removed domain:', name)

conn.commit()
print('domains now:', conn.execute('select name, port from domain where pid = ?', (SITE_ID,)).fetchall())
print('ssl_status:', ssl['ssl_status'], 'force_https:', ssl['force_https'])
