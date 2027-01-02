#
# truly_call_directory's iPhone side through CocoaPods, for a build with
# Swift Package Manager off (truly_call_directory/Package.swift is the same
# code). CallKit's Call Directory manager: reload the app's extension, ask
# whether it is turned on, open its page in Settings (2026-12-14).
#
Pod::Spec.new do |s|
  s.name             = 'truly_call_directory'
  s.version          = '0.1.0'
  s.summary          = "Call blocking and spam labels on an iPhone through the app's Call Directory extension."
  s.homepage         = 'https://trulysuite.com'
  s.license          = { :type => 'Proprietary' }
  s.author           = { 'Truly Suite' => 'trulysuite.com' }
  s.source           = { :path => '.' }
  s.source_files     = 'truly_call_directory/Sources/truly_call_directory/**/*.swift'
  s.dependency 'Flutter'
  s.platform         = :ios, '16.0'
  s.frameworks       = 'CallKit'
  s.pod_target_xcconfig = { 'DEFINES_MODULE' => 'YES' }
  s.swift_version    = '5.0'
end
