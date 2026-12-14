# JAVA_HOME: probe both workstation paths; first with bin/java wins.
# +2 = this station (jdk-21.0.13.1+2); +9 = other machine (jdk-21.0.13+9).
for _jdk in \
  "$HOME/tools/jdk-21.0.13.1+2" \
  "$HOME/tools/jdk-21.0.13+9"
do
  if [ -x "$_jdk/bin/java" ]; then
    export JAVA_HOME="$_jdk"
    break
  fi
done
unset _jdk
if [ -z "${JAVA_HOME:-}" ] || [ ! -x "$JAVA_HOME/bin/java" ]; then
  echo "env.sh: no JDK found under ~/tools (tried jdk-21.0.13.1+2, jdk-21.0.13+9)" >&2
  return 1 2>/dev/null || exit 1
fi
export ANDROID_HOME="$HOME/tools/android-sdk"
export ANDROID_SDK_ROOT="$ANDROID_HOME"
export PATH="$JAVA_HOME/bin:$ANDROID_HOME/cmdline-tools/latest/bin:$ANDROID_HOME/platform-tools:$PATH"
