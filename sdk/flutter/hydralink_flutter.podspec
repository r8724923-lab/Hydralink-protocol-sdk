Pod::Spec.new do |s|
  s.name             = 'hydralink_flutter'
  s.version          = '2.4.0'
  s.summary          = 'Flutter plugin for the HydraLink Underground SDK.'
  s.homepage         = 'https://github.com/r8724923-lab/Hydralink-protocol-sdk'
  s.source           = { :git => 'https://github.com/r8724923-lab/Hydralink-protocol-sdk.git', :tag => 'v4.2.0' }
  s.source_files     = 'ios/Classes/**/*', '../ios/**/*.swift'
  s.dependency 'Flutter'
  s.platform          = :ios, '15.0'
  s.swift_version     = '5.9'
end
