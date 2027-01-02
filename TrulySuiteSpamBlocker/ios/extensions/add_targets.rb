# Spam Shield's iPhone extension, added to the Xcode project on the build
# Mac (2026-12-14, the user asked for "native extension versions of Spam
# Shield").
#
# Why an extension: an iPhone lets no app see a call as it rings, so
# Android's live call screening cannot be done there. What iOS allows is a
# Call Directory extension: the app gives iOS the numbers to block and the
# numbers to label "Spam" ahead of time, and iOS acts on every call itself.
# The extension's code is in CallDirectory/ next to this file; the app's side
# (writing the numbers into the App Group, reloading the extension, its
# state in Settings) is packages/truly_call_directory.
#
# Why a script: nobody here has a Mac, and a hand-edited project.pbxproj with
# a new target is easy to get wrong and impossible to check on Windows. So
# tools/apple/apple_build.yml runs this (with the xcodeproj gem, CocoaPods'
# own) in its checkout before pod install, and the target exists only
# there; the project.pbxproj in git stays Flutter's.
#
# What it does, each time and safely more than once:
#   * the Runner target signed with Runner/Runner.entitlements (the App Group
#     group.com.trulysuite.spamblocker, shared with the extension);
#   * a "CallDirectory" app extension target (Swift, iOS 16), bundle id
#     com.trulysuite.spamblocker.CallDirectory, CallKit linked, with its
#     own Info.plist and entitlements (the same App Group); Debug, Release
#     and Profile like Runner's (Flutter archives with Release);
#   * its settings from CallDirectory/CallDirectory.xcconfig only, which
#     takes just Flutter's Generated.xcconfig for the version (the
#     extension's must be the app's); never Flutter's Debug/Release
#     xcconfigs, which bring in CocoaPods' settings for Runner;
#   * embedded in the app ("Embed App Extensions", PlugIns), placed before
#     Flutter's "Thin Binary" script (after it, Xcode 15+ stops on a build
#     cycle), and Runner depending on it so it is built first.
require 'xcodeproj'

IOS_DIR = File.expand_path('..', __dir__)
PROJECT_PATH = File.join(IOS_DIR, 'Runner.xcodeproj')
NAME = 'CallDirectory'
BUNDLE_ID = 'com.trulysuite.spamblocker.CallDirectory'
DEPLOYMENT = '16.0'
# Paths from ios/ (SRCROOT).
EXT_DIR = 'extensions/CallDirectory'
RUNNER_ENTITLEMENTS = 'Runner/Runner.entitlements'

def say(text)
  puts "add_targets: #{text}"
end

project = Xcodeproj::Project.open(PROJECT_PATH)
runner = project.targets.find { |t| t.name == 'Runner' }
abort 'add_targets: no Runner target in Runner.xcodeproj' unless runner

# ------------------------------------------------------------ the app
runner.build_configurations.each do |config|
  config.build_settings['CODE_SIGN_ENTITLEMENTS'] = RUNNER_ENTITLEMENTS
end
say "Runner signed with #{RUNNER_ENTITLEMENTS} (#{runner.build_configurations.map(&:name).join(', ')})"

# The entitlements file shown in the project too (not built, only read).
runner_group = project.main_group.children.find { |g| g.display_name == 'Runner' }
if runner_group && runner_group.files.none? { |f| f.path == 'Runner.entitlements' }
  runner_group.new_reference('Runner.entitlements')
end

# ------------------------------------------------------- the extension
group = project.main_group.children.find { |g| g.display_name == NAME }
group ||= project.main_group.new_group(NAME, EXT_DIR)

def file_ref(group, path)
  group.files.find { |f| f.path == path } || group.new_reference(path)
end

swift_ref = file_ref(group, 'CallDirectoryHandler.swift')
file_ref(group, 'Info.plist')
file_ref(group, 'CallDirectory.entitlements')
xcconfig_ref = file_ref(group, 'CallDirectory.xcconfig')

target = project.targets.find { |t| t.name == NAME }
if target
  say "#{NAME} target already there: checked"
else
  target = project.new_target(:app_extension, NAME, :ios, DEPLOYMENT, nil, :swift)
  say "#{NAME} target added (app extension, iOS #{DEPLOYMENT}, Swift)"
end

# Profile as well as Debug and Release, as Runner has.
runner.build_configurations.map(&:name).each do |name|
  next if target.build_configurations.any? { |c| c.name == name }
  target.add_build_configuration(name, name == 'Debug' ? :debug : :release)
  say "#{NAME}: #{name} configuration added"
end

target.build_configurations.each do |config|
  config.base_configuration_reference = xcconfig_ref
  s = config.build_settings
  s['PRODUCT_BUNDLE_IDENTIFIER'] = BUNDLE_ID
  s['PRODUCT_NAME'] = '$(TARGET_NAME)'
  s['INFOPLIST_FILE'] = "#{EXT_DIR}/Info.plist"
  s['GENERATE_INFOPLIST_FILE'] = 'NO'
  s['CODE_SIGN_ENTITLEMENTS'] = "#{EXT_DIR}/CallDirectory.entitlements"
  s['CODE_SIGN_STYLE'] = 'Automatic'
  s['SWIFT_VERSION'] = '5.0'
  s['IPHONEOS_DEPLOYMENT_TARGET'] = DEPLOYMENT
  s['TARGETED_DEVICE_FAMILY'] = '1,2'
  s['SKIP_INSTALL'] = 'YES'
  s['APPLICATION_EXTENSION_API_ONLY'] = 'YES'
  s['CLANG_ENABLE_MODULES'] = 'YES'
  s['ENABLE_BITCODE'] = 'NO'
  s['LD_RUNPATH_SEARCH_PATHS'] = [
    '$(inherited)',
    '@executable_path/Frameworks',
    '@executable_path/../../Frameworks',
  ]
  s['SWIFT_OPTIMIZATION_LEVEL'] = config.name == 'Debug' ? '-Onone' : '-O'
  s['SWIFT_COMPILATION_MODE'] = 'wholemodule' unless config.name == 'Debug'
end
say "#{NAME}: #{BUNDLE_ID}, settings set (#{target.build_configurations.map(&:name).join(', ')})"

unless target.source_build_phase.files_references.include?(swift_ref)
  target.add_file_references([swift_ref])
  say "#{NAME}: CallDirectoryHandler.swift in its sources"
end

unless target.frameworks_build_phase.files_references.any? { |f| f && f.path.to_s.end_with?('CallKit.framework') }
  target.add_system_framework('CallKit')
  say "#{NAME}: CallKit.framework linked"
end

# ---------------------------------------------- embedded in the app
embed = runner.copy_files_build_phases.find { |p| p.name == 'Embed App Extensions' }
unless embed
  embed = runner.new_copy_files_build_phase('Embed App Extensions')
  say 'Runner: "Embed App Extensions" phase added'
end
embed.dst_subfolder_spec = '13' # PlugIns
embed.dst_path = ''
unless embed.files_references.include?(target.product_reference)
  build_file = embed.add_file_reference(target.product_reference, true)
  build_file.settings = { 'ATTRIBUTES' => ['RemoveHeadersOnCopy'] }
  say "Runner: #{NAME}.appex embedded"
end

# Before "Thin Binary" (Flutter's embed_and_thin script).
thin = runner.build_phases.find { |p| p.display_name == 'Thin Binary' }
if thin
  phases = runner.build_phases
  if phases.index(embed) > phases.index(thin)
    phases.delete(embed)
    phases.insert(phases.index(thin), embed)
    say 'Runner: "Embed App Extensions" moved before "Thin Binary"'
  end
end

unless runner.dependencies.any? { |d| d.target == target }
  runner.add_dependency(target)
  say "Runner: depends on #{NAME}"
end

# Automatic signing, and the App Groups capability on both App IDs.
attributes = project.root_object.attributes
attributes['TargetAttributes'] ||= {}
[runner, target].each do |t|
  a = (attributes['TargetAttributes'][t.uuid] ||= {})
  a['CreatedOnToolsVersion'] ||= '15.0'
  a['ProvisioningStyle'] = 'Automatic'
  a['SystemCapabilities'] ||= {}
  a['SystemCapabilities']['com.apple.ApplicationGroups.iOS'] = { 'enabled' => '1' }
end

project.save
say "saved #{PROJECT_PATH}"
say "build phases of Runner: #{runner.build_phases.map(&:display_name).join(' > ')}"
