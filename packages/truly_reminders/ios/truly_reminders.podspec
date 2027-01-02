# truly_reminders on the iPhone through CocoaPods, for a build with Swift
# Package Manager off (Package.swift is the same code).
Pod::Spec.new do |s|
  s.name             = 'truly_reminders'
  s.version          = '0.1.0'
  s.summary          = 'Reminders as iPhone notifications.'
  s.homepage         = 'https://trulysuite.com'
  s.license          = { :type => 'Proprietary' }
  s.author           = { 'Truly Suite' => 'trulysuite.com' }
  s.source           = { :path => '.' }
  s.source_files     = 'truly_reminders/Sources/truly_reminders/**/*.swift'
  s.resource_bundles = { 'truly_reminders_privacy' => ['truly_reminders/Sources/truly_reminders/PrivacyInfo.xcprivacy'] }
  s.dependency 'Flutter'
  s.frameworks       = 'UIKit', 'UserNotifications'
  s.platform         = :ios, '15.0'
  s.swift_version    = '5.0'
end
