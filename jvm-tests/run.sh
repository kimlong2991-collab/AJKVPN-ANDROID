#!/bin/bash
# usage: run.sh <TestClass> ; compiles core + tests, starts python server+backend, runs, cleans up
cd /home/claude/jtest
rm -rf out && mkdir out
java -m jdk.compiler/com.sun.tools.javac.Main -d out /home/claude/AJKVPN/app/src/main/java/com/ajkvpn/kh/core/*.java src/com/ajkvpn/kh/core/*.java > compile.log 2>&1 || { grep -v Picked compile.log; exit 2; }
pkill -f "ajk.server" ; pkill -f backend.py ; pkill -f proxy.py
(cd /home/claude/AJK-VPN && python3 -m ajk.server -c /home/claude/jtest/env/config.json > /home/claude/jtest/env/server.log 2>&1 &)
(python3 /home/claude/jtest/env/backend.py > /home/claude/jtest/env/backend.log 2>&1 &)
(python3 /home/claude/jtest/env/proxy.py > /home/claude/jtest/env/proxy.out 2>&1 &)   # mock HTTP proxy for ProxyTest (copy jvm-tests/proxy.py to env/)
sleep 4
timeout ${T:-240} java -cp out com.ajkvpn.kh.core.$1 "${@:2}" 2>&1 | grep -v Picked
rc=${PIPESTATUS[0]}
pkill -f "ajk.server" ; pkill -f backend.py ; pkill -f proxy.py
exit $rc
