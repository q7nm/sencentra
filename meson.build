project('sencentra', version: run_command('python3', files('packaging/read-version.py')[0], '--pom', files('pom.xml')[0], check: true).stdout().strip(), meson_version: '>=1.4.0')

installer_version_option = host_machine.system() == 'darwin' ? '--macos-installer' : '--installer'
installer_version = run_command('python3', files('packaging/read-version.py')[0],
  installer_version_option, '--pom', files('pom.xml')[0], check: true).stdout().strip()

if meson.is_cross_build()
  error('Build Sencentra packages on the target operating system')
endif

platform = host_machine.system()
if platform not in ['linux', 'windows', 'darwin']
  error('Unsupported Sencentra build platform')
endif

sh = find_program('bash', native: true)
maven = find_program(platform == 'windows' ? 'mvn.cmd' : 'mvn', native: true)
java = find_program('java', native: true)
find_program('glib-compile-resources', native: true)
checks = get_option('checks') ? 'checks' : 'skip'
id = 'io.github.q7nm.sencentra'
pkgdir = get_option('libexecdir') / 'sencentra'

jar = custom_target(
  'sencentra-jar',
  output: 'sencentra.jar',
  command: [sh, files('packaging/build-java.sh'), meson.project_source_root(),
            meson.current_build_dir(), maven.full_path(), java.full_path(), checks] + get_option('maven_options'),
  build_by_default: true,
  build_always_stale: true,
  console: true,
)

run_target('regression', command: [sh, files('packaging/build-java.sh'),
  meson.project_source_root(), meson.current_build_dir(), maven.full_path(), java.full_path(), 'regression']
  + get_option('maven_options'))

i18n = import('i18n')
subdir('po')

desktop = i18n.merge_file(
  input: 'data/' + id + '.desktop',
  output: id + '.desktop',
  po_dir: 'po',
  type: 'desktop',
  install: platform == 'linux',
  install_dir: get_option('datadir') / 'applications',
)
metainfo = i18n.merge_file(
  input: 'data/' + id + '.metainfo.xml',
  output: id + '.metainfo.xml',
  po_dir: 'po',
  type: 'xml',
  install: platform == 'linux',
  install_dir: get_option('datadir') / 'metainfo',
)

test('jar-help', java, args: ['--enable-native-access=ALL-UNNAMED',
  '-Dsencentra.launch.direct=true', '-jar', jar, '--help'])

if platform == 'linux'
  configure_file(input: 'packaging/linux/sencentra.in', output: 'sencentra',
    configuration: {
      'APPDIR': get_option('prefix') / pkgdir,
      'LOCALEDIR': get_option('prefix') / get_option('localedir'),
    },
    install: true, install_dir: get_option('bindir'), install_mode: 'rwxr-xr-x')
  meson.add_install_script(sh, files('packaging/linux/install-java.sh'), meson.current_build_dir(), pkgdir)
  install_data('LICENSE', install_dir: get_option('datadir') / 'licenses/sencentra')
  install_data('data/icons/hicolor/scalable/apps/' + id + '.svg',
    install_dir: get_option('datadir') / 'icons/hicolor/scalable/apps')
  install_data('data/icons/hicolor/symbolic/apps/' + id + '-symbolic.svg',
    install_dir: get_option('datadir') / 'icons/hicolor/symbolic/apps')
  metadata_checks = []
  if get_option('checks')
    desktop_validate = find_program('desktop-file-validate')
    appstream = find_program('appstreamcli')
    metadata_checks += [custom_target('validate-metadata', input: [desktop, metainfo], output: 'metadata.ok',
      command: [sh, '-eu', '-c', '"$1" "$3"; "$2" validate --no-net --pedantic "$4"; touch "$5"', 'metadata-check',
        desktop_validate, appstream, '@INPUT0@', '@INPUT1@', '@OUTPUT@'], build_by_default: true)]
  endif
  linux_distribution = files('packaging/linux/distribution.sh')
  meson_program = find_program('meson', native: true)
  python = find_program('python3', native: true)
  run_target('flatpak-maven-sources-update', command: [python, files('packaging/linux/update-maven-sources.py'),
    '--maven', maven.full_path()])
  run_target('flatpak-maven-sources-check', command: [python, files('packaging/linux/update-maven-sources.py'),
    '--check', '--maven', maven.full_path()])
  run_target('linux-archive', command: [sh, linux_distribution, 'archive', meson.project_source_root(),
    meson.current_build_dir(), meson.project_version(), meson_program, get_option('prefix') / get_option('bindir'),
    get_option('prefix') / get_option('datadir'), get_option('prefix') / get_option('localedir')],
    depends: [jar, desktop, metainfo] + catalogs[0] + catalog_checks + metadata_checks)
  run_target('flatpak-bundle', command: [sh, linux_distribution, 'flatpak',
    meson.project_source_root(), meson.current_build_dir(), meson.project_version()])
else
  run_target('installer', command: [sh, files('packaging/native.sh'),
    meson.project_source_root(), meson.current_build_dir(), platform,
    installer_version, checks, meson.project_version()], depends: [jar] + catalogs[0] + catalog_checks)
  run_target('installer-gui-check', command: [sh, files('packaging/native.sh'),
    meson.project_source_root(), meson.current_build_dir(), platform,
    installer_version, 'gui-check', meson.project_version()])
endif
