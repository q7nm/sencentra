project('sencentra', version: '0.1.0', meson_version: '>=1.4.0')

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
  if get_option('checks')
    desktop_validate = find_program('desktop-file-validate')
    appstream = find_program('appstreamcli')
    custom_target('validate-metadata', input: [desktop, metainfo], output: 'metadata.ok',
      command: [sh, '-eu', '-c', '"$1" "$3"; "$2" validate --no-net "$4"; touch "$5"', 'metadata-check',
        desktop_validate, appstream, '@INPUT0@', '@INPUT1@', '@OUTPUT@'], build_by_default: true)
  endif
else
  run_target('installer', command: [sh, files('packaging/native.sh'),
    meson.project_source_root(), meson.current_build_dir(), platform,
    get_option('installer_version'), checks], depends: [jar] + catalogs[0] + catalog_checks)
endif
