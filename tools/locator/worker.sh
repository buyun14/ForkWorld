#!/bin/bash
set -eu
umask 077
cd "$RUNTIME_DIRECTORY"
ln -sfn "$INSTANCE/libraries" libraries
mkdir -p mods
cp "$INSTANCE/eula.txt" .
for pattern in geckolib unbound theabyss keenlib forbidden_chimera; do
    for file in "$INSTANCE"/mods/"$pattern"-*.jar; do
        if test -f "$file"; then ln -sf "$file" mods/; fi
    done
done
ln -sf /opt/forkworld-locator/worker.jar mods/forkworld.jar
python3 - "$CREDENTIALS_DIRECTORY/worldgen" <<'PY'
import gzip,struct,sys
b=gzip.open(sys.argv[1]).read()
field=b'\x04\x00\x04seed'
assert b.count(field)==1
seed=struct.unpack_from('>q',b,b.index(field)+len(field))[0]
open('server.properties','w').write(f"""level-seed={seed}
server-ip=127.0.0.1
server-port=46496
level-name=simulation
white-list=true
enforce-whitelist=true
online-mode=true
view-distance=2
simulation-distance=2
pause-when-empty-seconds=-1
""")
PY
exec /usr/bin/java -Xms384m -Xmx3072m -XX:ActiveProcessorCount=2 -Duser.home="$PWD" -Djna.tmpdir=/tmp \
  -Dterminal.jline=false -Dterminal.ansi=false -Dforkworld.worker=true \
  @libraries/net/neoforged/neoforge/26.3.0.119/unix_args.txt nogui
