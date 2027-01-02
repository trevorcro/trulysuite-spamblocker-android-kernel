# truly_web_auth on the iPhone through CocoaPods, for a build with Swift
# Package Manager off (Package.swift is the same code).
Pod::Spec.new do |s|
  s.name             = 'truly_web_auth'
  s.version          = '0.1.0'
  s.summary          = 'A web sign-in in ASWebAuthenticationSession.'
  s.homepage         = 'https://trulysuite.com'
  s.license          = { :type => 'Proprietary' }
  s.author           = { 'Truly Suite' => 'trulysuite.com' }
  s.source           = { :path => '.' }
  s.source_files     = 'truly_web_auth/Sources/truly_web_auth/**/*.swift'
  s.resource_bundles = { 'truly_web_auth_privacy' => ['truly_web_auth/Sources/truly_web_auth/PrivacyInfo.xcprivacy'] }
  s.dependency 'Flutter'
  s.platform         = :ios, '15.0'
  s.swift_version    = '5.0'
end
