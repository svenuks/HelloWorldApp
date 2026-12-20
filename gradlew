#!/bin/sh
# Gradle wrapper script for Unix
APP_HOME="$(cd "$(dirname "$0")" && pwd -P)"
APP_NAME="Gradle"
CLASSPATH="$APP_HOME/gradle/wrapper/gradle-wrapper.jar"

# Find Java
if [ -n "$JAVA_HOME" ]; then
    JAVACMD="$JAVA_HOME/bin/java"
else
    # Try Android Studio bundled JDK first
    AS_JAVA="/Applications/Android Studio.app/Contents/jbr/Contents/Home"
    if [ -x "$AS_JAVA/bin/java" ]; then
        JAVACMD="$AS_JAVA/bin/java"
        export JAVA_HOME="$AS_JAVA"
    else
        JAVACMD="java"
    fi
fi

exec "$JAVACMD" \
    -classpath "$CLASSPATH" \
    org.gradle.wrapper.GradleWrapperMain \
    "$@"
