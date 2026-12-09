catalogs = i18n.gettext('sencentra', preset: 'glib', args: [
  '--keyword=tr:1', '--keyword=trc:1c,2', '--keyword=trn:1,2',
  '--flag=tr:1:pass-java-printf-format',
  '--flag=trn:1:pass-java-printf-format', '--flag=trn:2:pass-java-printf-format',
], install: host_machine.system() == 'linux')

catalog_checks = []
if get_option('checks')
  fs = import('fs')
  msgfmt = find_program('msgfmt')
  foreach language : fs.read('LINGUAS').split()
    catalog_checks += [custom_target('validate-' + language + '-catalog', input: language + '.po',
      output: language + '.checked.mo', command: [msgfmt, '--check', '-o', '@OUTPUT@', '@INPUT@'],
      build_by_default: true)]
  endforeach
endif
