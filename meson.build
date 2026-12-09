project('sencentra', meson_version: '>=1.4.0')

if meson.is_cross_build()
  error('Build Sencentra packages on the target operating system')
endif

if build_machine.system() == 'windows'
  maven = find_program('mvn.cmd', native: true)
else
  maven = find_program('mvn', native: true)
endif
java = find_program('java', native: true)

pom = files('pom.xml')
jar = custom_target(
  'sencentra-jar',
  output: 'sencentra.jar',
  command: [
    maven, '-B', '-ntp', '-f', pom,
    '-Dsencentra.build.directory=' + (meson.current_build_dir() / 'maven'),
    '-Dsencentra.build.finalName=sencentra',
    '-Dsencentra.jar.directory=' + meson.current_build_dir(),
    '-Dmaven.jar.forceCreation=true',
    '-DskipTests', 'clean', 'package',
  ],
  build_by_default: true,
  build_always_stale: true,
  console: true,
)

test('jar-help', java, args: ['-jar', jar, '--help'], timeout: 90)
