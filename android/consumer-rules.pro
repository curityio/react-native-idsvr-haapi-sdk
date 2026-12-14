# R8 rules applied to every app that includes this module.
#
# The HAAPI Android SDK reaches slf4j-api 1.7 through jose4j and ships no slf4j binding.
# slf4j looks its binding up by name at run time and falls back to a no-op logger when
# there is none, so this class is meant to be missing; without this rule R8 stops an
# app's release build on it.
-dontwarn org.slf4j.impl.StaticLoggerBinder
