/usr/lib/jvm/java-25-openjdk/bin/java
--add-exports
java.base/jdk.internal.misc=ALL-UNNAMED
-XX:+UseG1GC
-Xmx256m
-cp
/home/mikaple/Projects/Crythst-mixti/poc/build/classes:/home/mikaple/Projects/Crythst-mixti/build/classes/java/main
poc.shapes.Stage2Bench
